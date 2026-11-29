package dev.orbitspace.sdk;

import dev.orbitspace.sdk.model.*;
import java.io.IOException;
import java.util.function.Consumer;

/** Durable Goal operations with explicit optimistic-concurrency versions. */
public final class Goals {
    private final OrbitSpaceClient client;
    Goals(OrbitSpaceClient client) { this.client = client; }
    public Goal create(CreateGoalRequest body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/goals", body, Goal.class); }
    public Goal get(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/goals/" + Endpoints.id(id), null, Goal.class); }
    public Goal start(String id, StartGoalRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/start", body); }
    public Goal pause(String id, PauseGoalRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/pause", body); }
    public Goal resume(String id, ResumeGoalRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/resume", body); }
    public Goal cancel(String id, CancelGoalRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/cancel", body); }
    private Goal mutate(String id, String suffix, Object body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/goals/" + Endpoints.id(id) + suffix, body, Goal.class); }
    public void watch(String id, Cancellation cancellation, SseStream.Options options, SseStream.Handler handler) throws IOException, InterruptedException {
        SseStream.watch(client, "/api/v1/goals/" + Endpoints.id(id) + "/events", cancellation, options, handler);
    }
    public OrbitSpaceClient.Observation<Goal> waitFor(String id, Cancellation cancellation) throws IOException, InterruptedException { return observe(id, cancellation, SseStream.Options.defaults(), observation -> {}); }
    public OrbitSpaceClient.Observation<Goal> observe(String id, Cancellation cancellation, SseStream.Options options, Consumer<OrbitSpaceClient.Observation<Goal>> observer) throws IOException, InterruptedException {
        return Observations.run(client, "/api/v1/goals/" + Endpoints.id(id) + "/events", () -> get(id), Goal::getStatus, cancellation, options, observer);
    }
}
