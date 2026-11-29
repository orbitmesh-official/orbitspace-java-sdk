package dev.orbitspace.sdk;

import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class AuthAndStreamTest {
    HttpServer server;
    ExecutorService executor;
    String base;
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(); server.setExecutor(executor); server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }
    @AfterEach void teardown() { server.stop(0); executor.shutdownNow(); }
    void handle(HttpHandler handler) { server.createContext("/", exchange -> { try { handler.handle(exchange); } finally { exchange.close(); } }); }
    static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes);
    }
    @Test void oauthIssuanceIsSingleFlightCachedAndExplicitlyInvalidated() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> { calls.incrementAndGet(); json(exchange, 200, "{\"access_token\":\"issued-token\",\"token_type\":\"Bearer\",\"expires_in\":3600}"); });
        ClientCredentials tokens = ClientCredentials.builder(base + "/oauth/token", "client").secret("secret").build();
        List<Future<String>> values = new ArrayList<>();
        for (int i = 0; i < 12; i++) values.add(executor.submit(tokens::token));
        for (Future<String> value : values) assertEquals("issued-token", value.get(3, TimeUnit.SECONDS));
        assertEquals(1, calls.get()); tokens.invalidate(); assertEquals("issued-token", tokens.token()); assertEquals(2, calls.get());
    }
    @Test void aCancelledWaiterDoesNotCancelSharedTokenIssuance() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> {
            calls.incrementAndGet(); arrived.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            json(exchange, 200, "{\"access_token\":\"shared\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        ClientCredentials tokens = ClientCredentials.builder(base + "/token", "client").secret("secret").build();
        Future<String> cancelled = executor.submit(tokens::token); assertTrue(arrived.await(2, TimeUnit.SECONDS)); cancelled.cancel(true);
        Future<String> continuing = executor.submit(tokens::token); release.countDown();
        assertEquals("shared", continuing.get(3, TimeUnit.SECONDS)); assertEquals(1, calls.get());
    }
    @Test void oauthMethodsEncodeCredentialsAndUseActualAssertionAudience() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>(), headers = new CopyOnWriteArrayList<>();
        handle(exchange -> { bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)); headers.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"))); json(exchange, 200, "{\"access_token\":\"token\",\"token_type\":\"bearer\"}"); });
        ClientCredentials.builder(base + "/token", "client:+@").secret("secret :+").scope("tasks:read tasks:write").build().token();
        String decoded = new String(Base64.getDecoder().decode(headers.get(0).substring(6)), StandardCharsets.UTF_8);
        assertEquals("client%3A%2B%40:secret+%3A%2B", decoded); assertTrue(bodies.get(0).contains("scope=tasks%3Aread+tasks%3Awrite"));
        ClientCredentials.builder(base + "/token", "client").secret("secret :+").method(ClientCredentials.Method.CLIENT_SECRET_POST).build().token();
        assertTrue(bodies.get(1).contains("client_secret=secret+%3A%2B")); assertEquals("null", headers.get(1));
        ClientCredentials.builder(base + "/token", "client").assertion(audience -> { assertEquals(URI.create(base + "/token"), audience); return "signed.assertion.value"; }).build().token();
        assertTrue(bodies.get(2).contains("client_assertion=signed.assertion.value")); assertFalse(bodies.get(2).contains("client_secret"));
    }
    @Test void oauthWithoutExpiryIsNotLongTermCachedAndFailuresAreRedacted() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> {
            int count = calls.incrementAndGet();
            json(exchange, count < 3 ? 200 : 401, count < 3 ? "{\"access_token\":\"token\",\"token_type\":\"Bearer\"}" : "{\"error_description\":\"secret-response-sentinel\"}");
        });
        ClientCredentials tokens = ClientCredentials.builder(base + "/token", "client").secret("client-secret-sentinel").build();
        tokens.token(); Thread.sleep(30); tokens.token(); Thread.sleep(30);
        IOException failure = assertThrows(IOException.class, tokens::token);
        assertFalse(failure.toString().contains("sentinel")); assertNull(failure.getCause()); assertEquals(3, calls.get());
    }
    @Test void authenticationFailuresAreNotRetriedAsTransportErrors() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> { calls.incrementAndGet(); json(exchange, 401, "{\"error\":\"invalid_client\"}"); });
        ClientCredentials provider = ClientCredentials.builder(base + "/token", "client").secret("secret").build();
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").tokenProvider(provider).build();
        assertThrows(IOException.class, () -> client.tasks().get("task"));
        assertEquals(1, calls.get());
    }
    @Test void parserHandlesBomCrLfMultilineEmptyDataAndIncompleteFrames() throws Exception {
        List<SseStream.Event> events = new ArrayList<>();
        String data = "\ufeffid: 9007199254740993\r\nevent: update\r\ndata: first\r\ndata: 你好🌍\r\n\r\nid: ignored\0value\ndata:\n\nid: partial\ndata: uncommitted";
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(2))) {
            assertTrue(SseStream.read(new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)), cancellation, 4096, event -> { events.add(event); return true; }));
        }
        assertEquals(2, events.size()); assertEquals("9007199254740993", events.get(0).id()); assertEquals("first\n你好🌍", events.get(0).data());
        assertEquals("message", events.get(1).type()); assertEquals("", events.get(1).data()); assertEquals("9007199254740993", events.get(1).id());
    }
    @Test void oversizedSseFramesAndMalformedUtf8Fail() throws Exception {
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(2))) {
            assertThrows(IOException.class, () -> SseStream.read(new ByteArrayInputStream(("data: " + "x".repeat(2000)).getBytes(StandardCharsets.UTF_8)), cancellation, 1024, e -> true));
            assertThrows(IOException.class, () -> SseStream.read(new ByteArrayInputStream(new byte[]{(byte)0xc3, 0x28}), cancellation, 1024, e -> true));
        }
    }
    @Test void reconnectUsesCommittedCursorAndNeverAnIncompleteFrameId() throws Exception {
        AtomicInteger calls = new AtomicInteger(); List<String> cursors = new CopyOnWriteArrayList<>();
        handle(exchange -> {
            int n = calls.incrementAndGet(); cursors.add(String.valueOf(exchange.getRequestHeaders().getFirst("Last-Event-ID")));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream"); exchange.sendResponseHeaders(200, 0);
            String data = n == 1 ? "id: 9007199254740993\ndata: first\n\nid: 9007199254740994\ndata: incomplete" : "id: 9007199254740994\ndata: second\n\n";
            exchange.getResponseBody().write(data.getBytes(StandardCharsets.UTF_8));
        });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").token("token").build();
        AtomicReference<String> committed = new AtomicReference<>(""); List<String> ids = new ArrayList<>();
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(3))) {
            client.tasks().watch("task", cancellation, new SseStream.Options("", committed::get, 2, 4096), event -> { ids.add(event.id()); committed.set(event.id()); return ids.size() < 2; });
        }
        assertEquals(List.of("null", "9007199254740993"), cursors); assertEquals(List.of("9007199254740993", "9007199254740994"), ids);
    }
    @Test void anIdleStreamIsCancelledWithoutRemoteWritesOrIdleSnapshotPolling() throws Exception {
        AtomicInteger snapshots = new AtomicInteger(), writes = new AtomicInteger();
        handle(exchange -> {
            if (!exchange.getRequestMethod().equals("GET")) writes.incrementAndGet();
            if (!exchange.getRequestURI().getPath().endsWith("/events")) { snapshots.incrementAndGet(); json(exchange, 200, "{\"id\":\"task\",\"status\":\"TASK_STATUS_RUNNING\"}"); }
            else {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream"); exchange.sendResponseHeaders(200, 0); exchange.getResponseBody().flush();
                try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").token("token").build();
        long start = System.nanoTime();
        try (Cancellation cancellation = Cancellation.after(Duration.ofMillis(350))) { assertThrows(IOException.class, () -> client.tasks().waitFor("task", cancellation)); }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2)); assertEquals(1, snapshots.get()); assertEquals(0, writes.get());
    }
    @Test void missingHistoryIsExposedRatherThanSilentlySkippingToLiveEvents() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> { calls.incrementAndGet(); json(exchange, 410, "{\"code\":\"EVENT_HISTORY_GONE\"}"); });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").token("token").build();
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(2))) {
            ApiError error = assertThrows(ApiError.class, () -> client.tasks().watch("task", cancellation, SseStream.Options.defaults(), event -> true));
            assertEquals(410, error.status()); assertEquals("EVENT_HISTORY_GONE", error.code());
        }
        assertEquals(1, calls.get());
    }
    @Test void temporarySseResponsesRecoverWithinTheSameBoundedObservation() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handle(exchange -> {
            if (calls.incrementAndGet() == 1) { exchange.getResponseHeaders().set("Retry-After", "0"); json(exchange, 503, "{\"code\":\"UNAVAILABLE\"}"); return; }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream"); exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("id: 1\ndata: ready\n\n".getBytes(StandardCharsets.UTF_8));
        });
        OrbitSpaceClient client = OrbitSpaceClient.builder().baseUrl(base).tenantId("team").token("token").build();
        List<String> values = new ArrayList<>();
        try (Cancellation cancellation = Cancellation.after(Duration.ofSeconds(3))) {
            client.tasks().watch("task", cancellation, SseStream.Options.defaults(), event -> { values.add(event.data()); return false; });
        }
        assertEquals(List.of("ready"), values); assertEquals(2, calls.get());
    }
}
