package dev.orbitspace.sdk;

import dev.orbitspace.sdk.model.*;
import java.io.IOException;
import java.util.function.Consumer;

/** Versioned Agent-service invocation operations. */
public final class Invocations {
    private final OrbitSpaceClient client;
    Invocations(OrbitSpaceClient client) { this.client = client; }
    public Invocation create(String deploymentId, CreateInvocationRequest body) throws IOException, InterruptedException {
        client.keyed(body); return client.request("POST", "/api/v1/agent-deployments/" + Endpoints.id(deploymentId) + "/invocations", body, Invocation.class);
    }
    public Invocation get(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/invocations/" + Endpoints.id(id), null, Invocation.class); }
    public Invocation cancel(String id, CancelInvocationRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, ":cancel", body); }
    public Invocation retry(String id, RetryInvocationRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, ":retry", body); }
    private Invocation mutate(String id, String suffix, Object body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/invocations/" + Endpoints.id(id) + suffix, body, Invocation.class); }
    public void watch(String id, Cancellation cancellation, SseStream.Options options, SseStream.Handler handler) throws IOException, InterruptedException {
        SseStream.watch(client, "/api/v1/invocations/" + Endpoints.id(id) + "/events", cancellation, options, handler);
    }
    public OrbitSpaceClient.Observation<Invocation> waitFor(String id, Cancellation cancellation) throws IOException, InterruptedException { return observe(id, cancellation, SseStream.Options.defaults(), observation -> {}); }
    public OrbitSpaceClient.Observation<Invocation> observe(String id, Cancellation cancellation, SseStream.Options options, Consumer<OrbitSpaceClient.Observation<Invocation>> observer) throws IOException, InterruptedException {
        return Observations.run(client, "/api/v1/invocations/" + Endpoints.id(id) + "/events", () -> get(id), Invocation::getStatus, cancellation, options, observer);
    }
}
