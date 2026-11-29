package dev.orbitspace.sdk;

import com.fasterxml.jackson.databind.*;
import dev.orbitspace.sdk.generated.ApiClient;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

/** Application REST/SSE client. Build a separate client/token provider per identity. */
public final class OrbitSpaceClient {
    private static final ExecutorService REQUESTS = new ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> { Thread t = new Thread(r, "orbitspace-rest"); t.setDaemon(true); return t; }, new ThreadPoolExecutor.AbortPolicy());
    final PolicyHttpClient http;
    final URI base;
    final ObjectMapper json;
    private final ApiClient generated;
    private final Tasks tasks;
    private final Invocations invocations;
    private final Goals goals;
    private final Approvals approvals;
    private final Artifacts artifacts;
    private OrbitSpaceClient(Builder b) {
        base = Endpoints.secure(b.baseUrl.replaceAll("/+$", ""));
        if (base.getRawQuery() != null) throw new IllegalArgumentException("API base cannot contain a query");
        if ((b.token == null) == (b.provider == null)) throw new IllegalArgumentException("Choose exactly one API Token or TokenProvider");
        if (b.token != null && b.token.isBlank()) throw new IllegalArgumentException("API Token cannot be blank");
        String fixedToken = b.token;
        TokenProvider provider = b.provider != null ? b.provider : () -> fixedToken;
        http = new PolicyHttpClient(b.http, base, base.getPath() + "/api/v1", provider, b.tenantId, b.timeout, b.retries);
        json = ApiClient.createDefaultObjectMapper();
        json.setDefaultPropertyInclusion(com.fasterxml.jackson.annotation.JsonInclude.Value.construct(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL, com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS));
        generated = new ApiClient() { @Override public HttpClient getHttpClient() { return http; } };
        generated.updateBaseUri(base.toString()); generated.setObjectMapper(json);
        generated.setResponseInterceptor(response -> {
            if (response.statusCode() >= 200 && response.statusCode() < 300) return;
            try (InputStream body = response.body()) {
                throw apiError(response.statusCode(), response.headers(), new String(body.readNBytes(65536), StandardCharsets.UTF_8));
            } catch (IOException failure) { throw new ApiError(response.statusCode(), "", response.headers().firstValue("X-Request-ID").orElse("")); }
        });
        tasks = new Tasks(this); invocations = new Invocations(this); goals = new Goals(this); approvals = new Approvals(this); artifacts = new Artifacts(this);
    }
    public static Builder builder() { return new Builder(); }
    public static final class Builder {
        private String baseUrl = "https://api.orbitspace.dev", tenantId, token;
        private TokenProvider provider;
        private HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        private Duration timeout = Duration.ofSeconds(30);
        private int retries = 2;
        public Builder baseUrl(String value) { baseUrl = value; return this; }
        public Builder tenantId(String value) { tenantId = value; return this; }
        public Builder token(String value) { token = value; return this; }
        public Builder tokenProvider(TokenProvider value) { provider = value; return this; }
        public Builder httpClient(HttpClient value) { http = value; return this; }
        public Builder timeout(Duration value) { timeout = value; return this; }
        public Builder retries(int value) { retries = value; return this; }
        public OrbitSpaceClient build() { return new OrbitSpaceClient(this); }
    }
    /** All admitted generated operations, sharing the SDK's credential boundary. */
    public <T> T api(Class<T> apiType) {
        if (!apiType.getPackageName().equals("dev.orbitspace.sdk.api")) throw new IllegalArgumentException("Not an admitted generated API class");
        try { return apiType.getConstructor(ApiClient.class).newInstance(generated); }
        catch (ReflectiveOperationException failure) { throw new IllegalArgumentException("Invalid generated API class"); }
    }
    public Tasks tasks() { return tasks; }
    public Invocations invocations() { return invocations; }
    public Goals goals() { return goals; }
    public Approvals approvals() { return approvals; }
    public Artifacts artifacts() { return artifacts; }
    URI endpoint(String path) { return URI.create(base + path); }
    <T> T request(String method, String path, Object body, Class<T> response) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint(path)).header("Accept", "application/json");
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        HttpResponse<String> result = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (result.statusCode() < 200 || result.statusCode() >= 300) throw apiError(result.statusCode(), result.headers(), result.body());
        if (response == Void.class || result.body().isBlank()) return null;
        return json.readValue(result.body(), response);
    }
    <T> T cancellable(Cancellation cancellation, Callable<T> work) throws IOException, InterruptedException {
        cancellation.check();
        Future<T> future;
        try { future = REQUESTS.submit(work); }
        catch (RejectedExecutionException failure) { throw new IOException("SDK REST concurrency limit reached"); }
        try (Cancellation.Hook ignored = cancellation.register(() -> future.cancel(true))) {
            try { return future.get(); }
            catch (CancellationException cancelled) { cancellation.check(); throw new IOException("Request cancelled"); }
            catch (ExecutionException failed) {
                if (failed.getCause() instanceof IOException io) throw io;
                if (failed.getCause() instanceof InterruptedException interrupted) throw interrupted;
                if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new IOException("REST operation failed");
            }
        } finally { if (!future.isDone()) future.cancel(true); }
    }
    ApiError apiError(int status, HttpHeaders headers, String body) {
        String code = "", requestId = headers.firstValue("X-Request-ID").orElse("");
        try {
            JsonNode value = json.readTree(body);
            if (value != null) {
                for (JsonNode candidate : new JsonNode[]{value.path("code"), value.path("reason"), value.path("error").path("code")}) {
                    if (candidate.isTextual() && !candidate.asText().isBlank()) { code = candidate.asText(); break; }
                }
                if (requestId.isBlank() && value.path("request_id").isTextual()) requestId = value.path("request_id").asText();
            }
        } catch (IOException ignored) {}
        if (code.length() > 200) code = "";
        if (requestId.length() > 200) requestId = "";
        return new ApiError(status, code, requestId);
    }
    void keyed(Object body) { requiredField(body, "idempotency_key", false); }
    void versioned(Object body) { requiredField(body, "expected_state_version", true); }
    private void requiredField(Object body, String field, boolean decimal) {
        JsonNode value = json.valueToTree(body);
        if (value == null || !value.path(field).isTextual() || value.path(field).asText().isBlank()) throw new IllegalArgumentException(field + " is required");
        String text = value.path(field).asText();
        if (decimal && (!text.matches("0|[1-9][0-9]{0,19}") || new java.math.BigInteger(text).bitLength() > 64)) throw new IllegalArgumentException("State version must be a uint64 decimal string");
    }
    static String state(String wire) {
        if (wire == null) return "";
        return wire.replaceFirst("^(TASK|INVOCATION|GOAL)_STATUS_", "").toLowerCase(java.util.Locale.ROOT);
    }
    static boolean stopped(String state) {
        return java.util.Set.of("completed", "succeeded", "failed", "cancelled", "canceled", "achieved", "waiting_input", "waiting_approval", "paused").contains(state);
    }
    public record Observation<T>(T snapshot, String state, String observedCursor) {}
}
