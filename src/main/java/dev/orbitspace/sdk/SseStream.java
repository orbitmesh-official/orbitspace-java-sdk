package dev.orbitspace.sdk;

import java.io.*;
import java.net.http.*;
import java.nio.charset.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Bounded SSE reader with explicit committed-cursor recovery. */
public final class SseStream {
    private SseStream() {}
    public record Event(String id, String type, String data) {}
    @FunctionalInterface public interface Handler {
        /** Return false to stop locally. Commit durable side effects/cursor before returning. */
        boolean onEvent(Event event) throws IOException;
    }
    public record Options(String after, Supplier<String> committedCursor, int maxReconnects, int maxEventBytes) {
        public Options {
            if (after == null || after.contains("\r") || after.contains("\n") || maxReconnects < 0 || maxReconnects > 20 || maxEventBytes < 1024 || maxEventBytes > (4 << 20)) throw new IllegalArgumentException("Invalid SSE options");
        }
        public static Options defaults() { return new Options("", null, 3, 1 << 20); }
        String cursor() {
            String value = committedCursor == null ? after : committedCursor.get();
            if (value == null || value.contains("\r") || value.contains("\n")) throw new IllegalArgumentException("Invalid committed cursor");
            return value;
        }
    }
    static void watch(OrbitSpaceClient client, String path, Cancellation cancellation, Options options, Handler handler) throws IOException, InterruptedException {
        for (int reconnect = 0; ; reconnect++) {
            cancellation.check();
            String committed = options.cursor();
            HttpRequest.Builder builder = HttpRequest.newBuilder(client.endpoint(path)).header("Accept", "text/event-stream").header("Cache-Control", "no-cache");
            if (!committed.isEmpty()) builder.header("Last-Event-ID", committed);
            HttpRequest request = client.http.prepare(builder.GET().build(), client.http.timeout);
            CompletableFuture<HttpResponse<InputStream>> pending = client.http.delegate.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            IOException transportError = null;
            long serverDelay = 0;
            try (Cancellation.Hook pendingHook = cancellation.register(() -> pending.cancel(true))) {
                HttpResponse<InputStream> response;
                try { response = pending.get(); }
                catch (ExecutionException error) { throw new IOException("SSE connection failed", error.getCause()); }
                catch (CancellationException error) { cancellation.check(); throw new IOException("SSE connection cancelled"); }
                try (InputStream input = response.body(); Cancellation.Hook bodyHook = cancellation.register(input::close)) {
                    if (response.statusCode() == 204) return;
                    if (response.statusCode() != 200) {
                        String body = new String(input.readNBytes(65536), StandardCharsets.UTF_8);
                        ApiError error = client.apiError(response.statusCode(), response.headers(), body);
                        if (response.statusCode() == 429 || response.statusCode() == 502 || response.statusCode() == 503 || response.statusCode() == 504)
                            throw new TransientResponse(error, PolicyHttpClient.retryAfter(response.headers().firstValue("Retry-After").orElse("")));
                        throw error;
                    }
                    if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")) throw new IOException("Unexpected SSE content type");
                    if (!read(input, cancellation, options.maxEventBytes, handler)) return;
                }
            } catch (HandlerError error) { throw error.original; }
            catch (IOException error) { transportError = error; if (error instanceof TransientResponse temporary) serverDelay = temporary.retryAfter; }
            finally { if (!pending.isDone()) pending.cancel(true); }
            cancellation.check();
            if (reconnect >= options.maxReconnects) {
                if (transportError instanceof TransientResponse temporary) throw temporary.apiError;
                throw transportError != null ? transportError : new IOException("SSE reconnect limit reached");
            }
            CountDownLatch wake = new CountDownLatch(1);
            try (Cancellation.Hook hook = cancellation.register(wake::countDown)) { wake.await(Math.max(serverDelay, Math.min(2000, 200L << Math.min(reconnect, 3))), TimeUnit.MILLISECONDS); }
        }
    }
    private static final class TransientResponse extends IOException {
        final ApiError apiError;
        final long retryAfter;
        TransientResponse(ApiError apiError, long retryAfter) { super("SSE endpoint temporarily unavailable"); this.apiError = apiError; this.retryAfter = retryAfter; }
    }
    private static final class HandlerError extends IOException {
        final IOException original;
        HandlerError(IOException original) { this.original = original; }
    }
    static boolean read(InputStream input, Cancellation cancellation, int maximum, Handler handler) throws IOException {
        Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT));
        Lines lines = new Lines(reader, maximum);
        String id = "", type = "message";
        StringBuilder data = new StringBuilder();
        boolean first = true, hasData = false;
        int size = 0;
        for (String line; (line = lines.next()) != null;) {
            cancellation.check();
            if (first && line.startsWith("\ufeff")) line = line.substring(1);
            first = false;
            if (line.isEmpty()) {
                if (hasData) {
                    data.setLength(data.length() - 1);
                    try { if (!handler.onEvent(new Event(id, type.isEmpty() ? "message" : type, data.toString()))) return false; }
                    catch (IOException error) { throw new HandlerError(error); }
                }
                data.setLength(0); type = "message"; hasData = false; size = 0;
                continue;
            }
            size += line.getBytes(StandardCharsets.UTF_8).length + 1;
            if (size > maximum) throw new IOException("SSE event exceeds byte limit");
            if (line.startsWith(":")) continue;
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) value = value.substring(1);
            switch (field) {
                case "id" -> { if (value.indexOf('\0') < 0) id = value; }
                case "event" -> type = value;
                case "data" -> { data.append(value).append('\n'); hasData = true; }
                default -> { }
            }
        }
        // EOF never dispatches an unfinished frame or promotes its cursor.
        return true;
    }
    private static final class Lines {
        final Reader reader;
        final int maximum;
        boolean skipLf;
        Lines(Reader reader, int maximum) { this.reader = reader; this.maximum = maximum; }
        String next() throws IOException {
            StringBuilder text = new StringBuilder();
            for (int c; (c = reader.read()) >= 0;) {
                if (skipLf) { skipLf = false; if (c == '\n') continue; }
                if (c == '\r') { skipLf = true; return text.toString(); }
                if (c == '\n') return text.toString();
                text.append((char)c);
                if (text.length() > maximum) throw new IOException("SSE line exceeds limit");
            }
            return text.length() == 0 ? null : text.toString();
        }
    }
}
