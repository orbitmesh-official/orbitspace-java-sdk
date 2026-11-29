package dev.orbitspace.sdk;

import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/** Shared credential boundary for generated and convenience REST operations. */
final class PolicyHttpClient extends HttpClient {
    final HttpClient delegate;
    final URI origin;
    final String prefix;
    final TokenProvider tokens;
    final String tenant;
    final Duration timeout;
    final int retries;
    static final long MAX_JSON_BYTES = 16L << 20;

    PolicyHttpClient(HttpClient delegate, URI origin, String prefix, TokenProvider tokens, String tenant, Duration timeout, int retries) {
        if (delegate.followRedirects() != Redirect.NEVER || delegate.cookieHandler().isPresent() || delegate.authenticator().isPresent())
            throw new IllegalArgumentException("HTTP client must disable redirects, cookies and implicit authentication");
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(5)) > 0 || retries < 0 || retries > 3)
            throw new IllegalArgumentException("Invalid REST deadline or retry count");
        if (tenant == null || tenant.isBlank() || tenant.contains("\r") || tenant.contains("\n")) throw new IllegalArgumentException("Tenant is required");
        this.delegate = delegate; this.origin = origin; this.prefix = prefix; this.tokens = tokens; this.tenant = tenant; this.timeout = timeout; this.retries = retries;
    }
    HttpRequest prepare(HttpRequest request, Duration remaining) throws IOException, InterruptedException {
        URI target = Endpoints.secure(request.uri().toString());
        if (!Endpoints.under(target, origin, prefix)) throw new IllegalArgumentException("Request is outside the configured API boundary");
        HttpRequest.Builder builder = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("authorization") && !name.equalsIgnoreCase("x-orbitspace-tenant"));
        long preparationDeadline = System.nanoTime() + remaining.toNanos();
        String token = tokens.token();
        if (token == null || token.isBlank() || token.contains("\r") || token.contains("\n")) throw new IOException("Access token unavailable");
        long left = preparationDeadline - System.nanoTime();
        if (left <= 0) throw new HttpTimeoutException("Authentication exceeded REST deadline");
        return builder.timeout(Duration.ofNanos(left)).setHeader("Authorization", "Bearer " + token).setHeader("X-OrbitSpace-Tenant", tenant).build();
    }
    @Override public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        Duration limit = request.timeout().filter(t -> t.compareTo(timeout) < 0).orElse(timeout);
        long deadline = System.nanoTime() + limit.toNanos();
        boolean read = request.method().equals("GET") || request.method().equals("HEAD");
        for (int attempt = 0; ; attempt++) {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new HttpTimeoutException("REST request deadline exceeded");
            HttpRequest prepared = prepare(request, Duration.ofNanos(left));
            HttpResponse<T> response;
            try { response = delegate.send(prepared, limited(handler)); }
            catch (IOException failure) {
                if (!read || attempt >= retries || failure instanceof HttpTimeoutException || failure instanceof java.net.ProtocolException) throw failure;
                pause(attempt, 0, deadline); continue;
            }
            if (!read || attempt >= retries || !(response.statusCode() == 429 || response.statusCode() == 502 || response.statusCode() == 503 || response.statusCode() == 504)) return boundedStream(response, deadline);
            long delay = retryAfter(response.headers().firstValue("Retry-After").orElse(""));
            if (delay > Math.max(0, deadline - System.nanoTime()) / 1_000_000) return boundedStream(response, deadline);
            if (response.body() instanceof InputStream stream) stream.close();
            pause(attempt, delay, deadline);
        }
    }
    @SuppressWarnings("unchecked")
    private static <T> HttpResponse<T> boundedStream(HttpResponse<T> response, long deadline) throws IOException {
        if (!(response.body() instanceof InputStream input)) return response;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) { input.close(); throw new HttpTimeoutException("REST response deadline exceeded"); }
        Cancellation lifetime = Cancellation.after(Duration.ofNanos(remaining));
        lifetime.register(input::close);
        InputStream bounded = new java.io.FilterInputStream(input) {
            @Override public int read() throws IOException { lifetime.check(); try { int value = in.read(); if (value < 0) close(); return value; } catch (IOException e) { lifetime.check(); throw e; } }
            @Override public int read(byte[] bytes, int offset, int count) throws IOException { lifetime.check(); try { int value = in.read(bytes, offset, count); if (value < 0) close(); return value; } catch (IOException e) { lifetime.check(); throw e; } }
            @Override public void close() throws IOException { try { in.close(); } finally { lifetime.close(); } }
        };
        return new WrappedResponse<>(response, (T)bounded);
    }
    private record WrappedResponse<T>(HttpResponse<T> delegate, T body) implements HttpResponse<T> {
        public int statusCode() { return delegate.statusCode(); }
        public HttpRequest request() { return delegate.request(); }
        public Optional<HttpResponse<T>> previousResponse() { return delegate.previousResponse(); }
        public HttpHeaders headers() { return delegate.headers(); }
        public Optional<javax.net.ssl.SSLSession> sslSession() { return delegate.sslSession(); }
        public URI uri() { return delegate.uri(); }
        public Version version() { return delegate.version(); }
    }
    static long retryAfter(String value) {
        try {
            if (value.matches("[0-9]{1,9}")) return Long.parseLong(value) * 1000;
            return Math.max(0, Duration.between(java.time.Instant.now(), ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis());
        } catch (RuntimeException ignored) { return 0; }
    }
    private static void pause(int attempt, long minimum, long deadline) throws InterruptedException, HttpTimeoutException {
        long millis = Math.max(minimum, ThreadLocalRandom.current().nextLong(100L << attempt, 201L << attempt));
        if (TimeUnit.MILLISECONDS.toNanos(millis) >= deadline - System.nanoTime()) throw new HttpTimeoutException("REST retry deadline exceeded");
        Thread.sleep(millis);
    }
    static <T> HttpResponse.BodyHandler<T> limited(HttpResponse.BodyHandler<T> handler) { return limited(handler, MAX_JSON_BYTES); }
    static <T> HttpResponse.BodyHandler<T> limited(HttpResponse.BodyHandler<T> handler, long maximum) {
        return info -> new HttpResponse.BodySubscriber<>() {
            final HttpResponse.BodySubscriber<T> body = handler.apply(info);
            Flow.Subscription subscription;
            long count;
            boolean failed;
            public CompletionStage<T> getBody() { return body.getBody(); }
            public void onSubscribe(Flow.Subscription value) { subscription = value; body.onSubscribe(value); }
            public void onNext(List<ByteBuffer> chunks) {
                for (ByteBuffer chunk : chunks) count += chunk.remaining();
                if (count > maximum) { failed = true; subscription.cancel(); body.onError(new IOException("REST response exceeds byte limit")); }
                else if (!failed) body.onNext(chunks);
            }
            public void onError(Throwable value) { if (!failed) body.onError(value); }
            public void onComplete() { if (!failed) body.onComplete(); }
        };
    }
    @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        try { return delegate.sendAsync(prepare(request, timeout), limited(handler)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return CompletableFuture.failedFuture(e); }
        catch (IOException | RuntimeException e) { return CompletableFuture.failedFuture(e); }
    }
    @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("HTTP push is not supported"));
    }
    @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
    @Override public Optional<Duration> connectTimeout() { return delegate.connectTimeout(); }
    @Override public Redirect followRedirects() { return Redirect.NEVER; }
    @Override public Optional<ProxySelector> proxy() { return delegate.proxy(); }
    @Override public SSLContext sslContext() { return delegate.sslContext(); }
    @Override public SSLParameters sslParameters() { return delegate.sslParameters(); }
    @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
    @Override public Version version() { return delegate.version(); }
    @Override public Optional<Executor> executor() { return delegate.executor(); }
}
