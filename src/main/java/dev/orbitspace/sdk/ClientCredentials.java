package dev.orbitspace.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Per-instance, single-flight OAuth client-credentials token provider. */
public final class ClientCredentials implements TokenProvider {
    public enum Method { CLIENT_SECRET_BASIC, CLIENT_SECRET_POST, PRIVATE_KEY_JWT }
    private static final ExecutorService ISSUANCE = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "orbitspace-oauth"); t.setDaemon(true); return t; });
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI endpoint;
    private final String clientId, secret, scope;
    private final Method method;
    private final Function<URI, String> assertion;
    private final HttpClient http;
    private final Duration timeout;
    private String accessToken;
    private Instant refreshAt = Instant.EPOCH;
    private long generation;
    private CompletableFuture<String> flight;

    public static Builder builder(String tokenEndpoint, String clientId) { return new Builder(tokenEndpoint, clientId); }
    public static final class Builder {
        private final String endpoint, clientId;
        private String secret = "", scope = "";
        private Method method = Method.CLIENT_SECRET_BASIC;
        private Function<URI, String> assertion;
        private HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        private Duration timeout = Duration.ofSeconds(20);
        private Builder(String endpoint, String clientId) { this.endpoint = endpoint; this.clientId = clientId; }
        public Builder secret(String value) { secret = value; return this; }
        public Builder scope(String value) { scope = value; return this; }
        public Builder method(Method value) { method = value; return this; }
        /** Sign an assertion for the supplied, validated token endpoint audience. */
        public Builder assertion(Function<URI, String> value) { assertion = value; method = Method.PRIVATE_KEY_JWT; return this; }
        public Builder httpClient(HttpClient value) { http = value; return this; }
        public Builder timeout(Duration value) { timeout = value; return this; }
        public ClientCredentials build() { return new ClientCredentials(this); }
    }
    private ClientCredentials(Builder b) {
        endpoint = Endpoints.secure(b.endpoint);
        if (b.clientId == null || b.clientId.isBlank() || b.method == null || b.scope == null || b.timeout == null || b.timeout.isNegative() || b.timeout.isZero() || b.timeout.compareTo(Duration.ofMinutes(2)) > 0)
            throw new IllegalArgumentException("Invalid OAuth configuration");
        if (b.http.followRedirects() != HttpClient.Redirect.NEVER || b.http.cookieHandler().isPresent() || b.http.authenticator().isPresent())
            throw new IllegalArgumentException("OAuth transport must disable redirects and implicit credentials");
        if (b.method == Method.PRIVATE_KEY_JWT ? b.assertion == null : b.secret == null || b.secret.isEmpty()) throw new IllegalArgumentException("OAuth client authentication is required");
        clientId = b.clientId; secret = b.secret; scope = b.scope; method = b.method; assertion = b.assertion; http = b.http; timeout = b.timeout;
    }
    /** Clears cached access tokens; credential rotation requires a new provider. */
    public synchronized void invalidate() { generation++; accessToken = null; refreshAt = Instant.EPOCH; flight = null; }
    @Override public String token() throws IOException, InterruptedException {
        CompletableFuture<String> current;
        synchronized (this) {
            if (accessToken != null && Instant.now().isBefore(refreshAt)) return accessToken;
            if (flight == null) {
                long revision = generation;
                CompletableFuture<String> created = new CompletableFuture<>();
                flight = created;
                ISSUANCE.execute(() -> {
                    try {
                        Issued issued = issue();
                        synchronized (this) {
                            if (generation == revision && flight == created) { accessToken = issued.token; refreshAt = issued.refreshAt; }
                        }
                        created.complete(issued.token);
                    } catch (Exception error) {
                        created.completeExceptionally(new IOException("OAuth token issuance failed"));
                    } finally { synchronized (this) { if (flight == created) flight = null; } }
                });
            }
            current = flight;
        }
        // Interrupting one caller never cancels the independently timed shared issuance.
        try { return current.get(); }
        catch (ExecutionException | CancellationException failure) { throw new IOException("OAuth token issuance failed"); }
    }
    private record Issued(String token, Instant refreshAt) {
        @Override public String toString() { return "Issued[redacted]"; }
    }
    private static String form(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private Issued issue() throws IOException, InterruptedException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("grant_type", "client_credentials");
        if (!scope.isBlank()) params.put("scope", scope);
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint).timeout(timeout).header("Accept", "application/json").header("Content-Type", "application/x-www-form-urlencoded");
        if (method == Method.CLIENT_SECRET_BASIC) {
            String basic = Base64.getEncoder().encodeToString((form(clientId) + ":" + form(secret)).getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "Basic " + basic);
        } else {
            params.put("client_id", clientId);
            if (method == Method.CLIENT_SECRET_POST) params.put("client_secret", secret);
            else {
                String value = assertion.apply(endpoint);
                if (value == null || value.isBlank()) throw new IOException("OAuth assertion unavailable");
                params.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
                params.put("client_assertion", value);
            }
        }
        String body = params.entrySet().stream().map(e -> form(e.getKey()) + "=" + form(e.getValue())).collect(Collectors.joining("&"));
        HttpResponse<String> response = http.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), PolicyHttpClient.limited(HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 65536));
        if (response.statusCode() != 200) throw new IOException("OAuth token issuance failed");
        JsonNode json = JSON.readTree(response.body());
        String token = json.path("access_token").asText("");
        if (!json.path("access_token").isTextual() || !json.path("token_type").isTextual() || token.isBlank() || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0 || !json.path("token_type").asText("").equalsIgnoreCase("Bearer")) throw new IOException("Invalid OAuth token response");
        Instant now = Instant.now(), next = now;
        if (json.has("expires_in")) {
            String value = json.get("expires_in").asText();
            if (!value.matches("[0-9]{1,9}")) throw new IOException("Invalid OAuth expiry");
            long seconds = Long.parseLong(value);
            next = now.plusSeconds(Math.max(0, seconds - Math.min(30, seconds / 10)));
        }
        return new Issued(token, next);
    }
}
