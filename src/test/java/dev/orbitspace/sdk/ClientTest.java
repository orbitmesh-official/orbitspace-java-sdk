package dev.orbitspace.sdk;

import com.sun.net.httpserver.*;
import dev.orbitspace.sdk.api.TaskServiceApi;
import dev.orbitspace.sdk.model.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ClientTest {
    HttpServer server;
    ExecutorService executor;
    String base;
    @TempDir Path temporary;
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(); server.setExecutor(executor); server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }
    @AfterEach void teardown() { server.stop(0); executor.shutdownNow(); }
    void handle(HttpHandler handler) { server.createContext("/", exchange -> { try { handler.handle(exchange); } finally { exchange.close(); } }); }
    static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes);
    }
    OrbitSpaceClient client() { return OrbitSpaceClient.builder().baseUrl(base).tenantId("team-a").token("api-sentinel").build(); }
    @Test void generatedAndConvenienceClientsPreserveWireValuesAndIdentity() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> {
            assertEquals("Bearer api-sentinel", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("team-a", exchange.getRequestHeaders().getFirst("X-OrbitSpace-Tenant"));
            calls.incrementAndGet(); respond(exchange, 200, "{\"id\":\"task\",\"status\":\"TASK_STATUS_FUTURE_VALUE\",\"state_version\":\"18446744073709551615\"}");
        });
        OrbitSpaceClient client = client();
        for (Task task : List.of(client.tasks().get("task"), client.api(TaskServiceApi.class).taskServiceGetTask("task"))) {
            assertEquals("TASK_STATUS_FUTURE_VALUE", task.getStatus());
            assertEquals("18446744073709551615", task.getStateVersion());
        }
        assertEquals(2, calls.get());
    }
    @Test void apiBoundaryIsCheckedBeforeObtainingCredentials() throws Exception {
        AtomicInteger tokens = new AtomicInteger();
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").tokenProvider(() -> { tokens.incrementAndGet(); return "secret"; }).build();
        for (String url : List.of(base + "/api/v1evil/tasks", base + "/api/v1/%2e%2e/private", base + "/api/v1/%252e%252e/private", "https://example.com/api/v1/tasks")) {
            assertThrows(IllegalArgumentException.class, () -> client.http.send(java.net.http.HttpRequest.newBuilder(URI.create(url)).GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString()));
        }
        assertEquals(0, tokens.get());
        assertThrows(IllegalArgumentException.class, () -> OrbitSpaceClient.builder().baseUrl("http://example.com").token("x").tenantId("a").build());
        assertThrows(IllegalArgumentException.class, () -> OrbitSpaceClient.builder().token("x").tokenProvider(() -> "y").tenantId("a").build());
    }
    @Test void arbitraryJsonPreservesExplicitNullAndDistinguishesUnset() throws Exception {
        OrbitSpaceClient client = client();
        assertFalse(client.json.readTree(client.json.writeValueAsBytes(new ReplyTaskInputRequestRequest())).has("response"));
        var explicit = client.json.readTree(client.json.writeValueAsBytes(new ReplyTaskInputRequestRequest().response(null)));
        assertTrue(explicit.has("response")); assertTrue(explicit.get("response").isNull());
        Map<String,Object> data = new LinkedHashMap<>();data.put("empty",null);data.put("nested",Arrays.asList(null,"value"));
        var nested = client.json.readTree(client.json.writeValueAsBytes(new ReplyTaskInputRequestRequest().response(data))).get("response");
        assertTrue(nested.has("empty")); assertTrue(nested.get("empty").isNull()); assertTrue(nested.get("nested").get(0).isNull());
        assertFalse(client.json.readTree(client.json.writeValueAsBytes(new ReplyTaskInputRequestRequest())).has("artifact_ids"));
        assertEquals(0, client.json.readTree(client.json.writeValueAsBytes(new ReplyTaskInputRequestRequest().artifactIds(List.of()))).get("artifact_ids").size());
    }
    @Test void readsRetryButWritesAreNeverAutomaticallyReplayed() throws Exception {
        AtomicInteger reads = new AtomicInteger(), writes = new AtomicInteger();
        handle(exchange -> {
            if (exchange.getRequestMethod().equals("GET")) { int count = reads.incrementAndGet(); respond(exchange, count < 3 ? 503 : 200, count < 3 ? "{}" : "{\"id\":\"task\"}"); }
            else { writes.incrementAndGet(); respond(exchange, 503, "{}"); }
        });
        assertEquals("task", client().tasks().get("task").getId());
        assertEquals(3, reads.get());
        assertThrows(ApiError.class, () -> client().tasks().create(new CreateTaskRequest().idempotencyKey("stable-job")));
        assertEquals(1, writes.get());
    }
    @Test void errorsExposeStatusCodeAndRequestIdWithoutRawBody() throws Exception {
        handle(exchange -> { exchange.getResponseHeaders().set("X-Request-ID", "req-123"); respond(exchange, 409, "{\"code\":\"STALE_VERSION\",\"request_id\":\"ignored-body-id\",\"message\":\"sensitive-body-sentinel\"}"); });
        ApiError failure = assertThrows(ApiError.class, () -> client().tasks().get("task"));
        assertEquals(409, failure.status()); assertEquals("STALE_VERSION", failure.code()); assertEquals("req-123", failure.requestId());
        assertFalse(failure.toString().contains("sensitive-body-sentinel"));
        assertThrows(IllegalArgumentException.class, () -> client().tasks().create(new CreateTaskRequest()));
        assertThrows(IllegalArgumentException.class, () -> client().tasks().resume("task", new ResumeTaskRequest().expectedStateVersion("01")));
        assertThrows(IllegalArgumentException.class, () -> client().tasks().resume("task", new ResumeTaskRequest().expectedStateVersion("18446744073709551616")));
    }
    @Test void kratosAndNestedErrorsRetainSemanticReasonAndBodyRequestId() throws Exception {
        handle(exchange -> respond(exchange, 403, exchange.getRequestURI().getPath().endsWith("reason")
            ? "{\"code\":403,\"reason\":\"ACCESS_DENIED\",\"request_id\":\"body-123\",\"message\":\"private-sentinel\"}"
            : "{\"error\":{\"code\":\"ACCESS_DENIED\",\"message\":\"private-sentinel\"},\"request_id\":\"body-123\"}"));
        OrbitSpaceClient client = client();
        for (String id : List.of("reason", "nested")) {
            for (boolean generated : List.of(false, true)) {
                ApiError error = assertThrows(ApiError.class, () -> {
                    if (generated) client.api(TaskServiceApi.class).taskServiceGetTask(id);
                    else client.tasks().get(id);
                });
                assertEquals(403, error.status()); assertEquals("ACCESS_DENIED", error.code()); assertEquals("body-123", error.requestId());
                assertFalse(error.toString().contains("private-sentinel"));
            }
        }
    }
    @Test void redirectsNeverForwardCredentials() throws Exception {
        AtomicInteger redirected = new AtomicInteger();
        handle(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/redirected")) { redirected.incrementAndGet(); respond(exchange, 200, "{}"); }
            else { exchange.getResponseHeaders().set("Location", base + "/redirected"); respond(exchange, 302, "{}"); }
        });
        assertEquals(302, assertThrows(ApiError.class, () -> client().tasks().get("task")).status());
        assertEquals(0, redirected.get());
        assertThrows(IllegalArgumentException.class, () -> OrbitSpaceClient.builder().baseUrl(base).tenantId("x").token("x").httpClient(java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.ALWAYS).build()).build());
    }
    @Test void retriesRespectRemainingBudgetAndResponseLimits() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> { calls.incrementAndGet(); exchange.getResponseHeaders().set("Retry-After", "100"); respond(exchange, 429, "12345678901234567890"); });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("a").token("x").timeout(Duration.ofMillis(500)).build();
        long start = System.nanoTime();
        assertThrows(ApiError.class, () -> client.tasks().get("task"));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2)); assertEquals(1, calls.get());
        assertThrows(IOException.class, () -> java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(URI.create(base)).build(), PolicyHttpClient.limited(java.net.http.HttpResponse.BodyHandlers.ofString(), 8)));
    }
    @Test void generatedClientErrorsAreNormalizedAndSlowBodiesHaveADeadline() throws Exception {
        handle(exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/error")) { respond(exchange, 403, "{\"code\":\"DENIED\",\"detail\":\"private-sentinel\"}"); return; }
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"id\":".getBytes(StandardCharsets.UTF_8)); exchange.getResponseBody().flush();
            try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").token("token").timeout(Duration.ofMillis(300)).build();
        ApiError error = assertThrows(ApiError.class, () -> client.api(TaskServiceApi.class).taskServiceGetTask("error"));
        assertEquals("DENIED", error.code()); assertFalse(error.toString().contains("private-sentinel"));
        long start = System.nanoTime();
        assertThrows(Exception.class, () -> client.api(TaskServiceApi.class).taskServiceGetTask("slow"));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
    }
    @Test void aLocalDeadlineCancelsAnInFlightRestSnapshot() throws Exception {
        handle(exchange -> { try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } respond(exchange, 200, "{\"id\":\"task\"}"); });
        long start = System.nanoTime();
        try (Cancellation cancellation = Cancellation.after(Duration.ofMillis(200))) {
            assertThrows(IOException.class, () -> client().tasks().waitFor("task", cancellation));
        }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
    }
    @Test void taskInputAndResumeLifecycleUsesAuthoritativeSnapshots() throws Exception {
        AtomicInteger phase = new AtomicInteger(), snapshots = new AtomicInteger(), events = new AtomicInteger();
        List<String> versions = new CopyOnWriteArrayList<>();
        handle(exchange -> {
            String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
            if (path.endsWith("/reply")) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(body.contains("9007199254740993")); assertTrue(body.contains("stable-reply")); assertTrue(body.contains("confirmed"));
                phase.set(1); respond(exchange, 200, "{\"id\":\"input\"}");
            } else if (path.endsWith("/resume")) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8); versions.add(body); respond(exchange, 200, "{\"id\":\"task\"}");
            } else if (path.endsWith("/events")) {
                events.incrementAndGet(); exchange.getResponseHeaders().set("Content-Type", "text/event-stream"); exchange.sendResponseHeaders(200, 0);
                try { Thread.sleep(80); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                exchange.getResponseBody().write("id: 9007199254740993\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
            } else if (method.equals("POST")) { respond(exchange, 200, "{\"id\":\"task\"}"); }
            else {
                int n = snapshots.incrementAndGet();
                String state = n % 2 == 1 ? "RUNNING" : phase.get() == 0 ? "WAITING_INPUT" : "COMPLETED";
                respond(exchange, 200, "{\"id\":\"task\",\"status\":\"TASK_STATUS_" + state + "\",\"state_version\":\"9007199254740993\"}");
            }
        });
        OrbitSpaceClient client = client();
        Task task = client.tasks().create(new CreateTaskRequest().workspaceId("workspace").workspaceAgentBindingId("binding").input("test").idempotencyKey("stable-job"));
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(5))) { assertEquals("waiting_input", client.tasks().waitFor(task.getId(), cancellation).state()); }
        client.tasks().replyInput("input", new ReplyTaskInputRequestRequest().expectedStateVersion("9007199254740993").idempotencyKey("stable-reply").response(Map.of("answer", "confirmed")));
        client.tasks().resume("task", new ResumeTaskRequest().expectedStateVersion("9007199254740993"));
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(5))) { assertEquals("completed", client.tasks().waitFor("task", cancellation).state()); }
        assertEquals(4, snapshots.get()); assertEquals(2, events.get()); assertEquals(1, versions.size());
    }
    ArtifactDownload receipt(byte[] bytes) throws Exception {
        return new ArtifactDownload().url(base + "/api/v1/artifact-downloads/object?signature=private-sentinel").sizeBytes(String.valueOf(bytes.length)).checksumSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))).expiresAt(OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(1));
    }
    @Test void downloadsAreCredentialFreeVerifiedAndAtomic() throws Exception {
        byte[] bytes = "verified document".getBytes(StandardCharsets.UTF_8);
        AtomicInteger downloads = new AtomicInteger();
        handle(exchange -> {
            assertNull(exchange.getRequestHeaders().getFirst("Authorization")); assertNull(exchange.getRequestHeaders().getFirst("X-OrbitSpace-Tenant"));
            downloads.incrementAndGet(); respond(exchange, 200, new String(bytes, StandardCharsets.UTF_8));
        });
        Path target = temporary.resolve("file"); Files.writeString(target, "old");
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(3))) {
            Artifacts.DownloadResult result = client().artifacts().downloadFile(receipt(bytes), target, Artifacts.DownloadOptions.apiOnly(1024), cancellation);
            assertEquals(bytes.length, result.sizeBytes()); assertArrayEquals(bytes, Files.readAllBytes(target));
        }
        ArtifactDownload bad = receipt(bytes).checksumSha256("0".repeat(64));
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(3))) { assertThrows(IOException.class, () -> client().artifacts().downloadFile(bad, target, Artifacts.DownloadOptions.apiOnly(1024), cancellation)); }
        assertArrayEquals(bytes, Files.readAllBytes(target));
        try (var files = Files.list(temporary)) { assertEquals(List.of(target), files.toList()); }
        assertEquals(2, downloads.get());
    }
    @Test void invalidArtifactReceiptsAndPrefixConfusionFailBeforeDownload() throws Exception {
        byte[] bytes = "valid".getBytes(StandardCharsets.UTF_8); AtomicInteger calls = new AtomicInteger();
        handle(exchange -> { calls.incrementAndGet(); respond(exchange, 200, "valid"); });
        List<ArtifactDownload> receipts = List.of(receipt(bytes).sizeBytes("100"), receipt(bytes).expiresAt(OffsetDateTime.now().minusSeconds(1)), receipt(bytes).url(base + "/api/v1/artifact-downloads-evil/object"), receipt(bytes).url(base + "/api/v1/artifact-downloads/%2e%2e/private"));
        for (ArtifactDownload receipt : receipts) try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(2))) {
            assertThrows(IllegalArgumentException.class, () -> client().artifacts().downloadFile(receipt, temporary.resolve("file"), Artifacts.DownloadOptions.apiOnly(10), cancellation));
        }
        assertEquals(0, calls.get());
    }
    @Test void signedUrlsAreNotIncludedInDownloadErrorsOrTheirCauseChain() throws Exception {
        byte[] bytes = "valid".getBytes(StandardCharsets.UTF_8);
        handle(exchange -> { exchange.getResponseHeaders().set("Location", base + "/elsewhere?signature=private-sentinel"); respond(exchange, 302, ""); });
        IOException failure;
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(2))) { failure = assertThrows(IOException.class, () -> client().artifacts().downloadFile(receipt(bytes), temporary.resolve("file"), Artifacts.DownloadOptions.apiOnly(10), cancellation)); }
        StringWriter text = new StringWriter(); failure.printStackTrace(new PrintWriter(text));
        assertFalse(text.toString().contains("private-sentinel")); assertNull(failure.getCause());
    }
}
