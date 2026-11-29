package dev.orbitspace.sdk;

import dev.orbitspace.sdk.model.*;
import java.io.IOException;
import java.util.function.Consumer;

/** Explicit Task writes and event-driven authoritative snapshots. */
public final class Tasks {
    private final OrbitSpaceClient client;
    Tasks(OrbitSpaceClient client) { this.client = client; }
    public Task create(CreateTaskRequest body) throws IOException, InterruptedException { client.keyed(body); return client.request("POST", "/api/v1/tasks", body, Task.class); }
    public Task get(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/tasks/" + Endpoints.id(id), null, Task.class); }
    public Task pause(String id, PauseTaskRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/pause", body); }
    public Task resume(String id, ResumeTaskRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/resume", body); }
    public Task cancel(String id, CancelTaskRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/cancel", body); }
    public Task retry(String id, RetryTaskRequest body) throws IOException, InterruptedException { client.versioned(body); return mutate(id, "/retry", body); }
    private Task mutate(String id, String suffix, Object body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/tasks/" + Endpoints.id(id) + suffix, body, Task.class); }
    public ListTaskInputRequestsResponse inputRequests(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/tasks/" + Endpoints.id(id) + "/input-requests", null, ListTaskInputRequestsResponse.class); }
    public RunInputRequest getInput(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/input-requests/" + Endpoints.id(id), null, RunInputRequest.class); }
    public RunInputRequest replyInput(String id, ReplyTaskInputRequestRequest body) throws IOException, InterruptedException {
        client.keyed(body); client.versioned(body);
        return client.request("POST", "/api/v1/input-requests/" + Endpoints.id(id) + "/reply", body, RunInputRequest.class);
    }
    public void watch(String id, Cancellation cancellation, SseStream.Options options, SseStream.Handler handler) throws IOException, InterruptedException {
        SseStream.watch(client, "/api/v1/tasks/" + Endpoints.id(id) + "/events", cancellation, options, handler);
    }
    public OrbitSpaceClient.Observation<Task> waitFor(String id, Cancellation cancellation) throws IOException, InterruptedException {
        return observe(id, cancellation, SseStream.Options.defaults(), observation -> {});
    }
    public OrbitSpaceClient.Observation<Task> observe(String id, Cancellation cancellation, SseStream.Options options, Consumer<OrbitSpaceClient.Observation<Task>> observer) throws IOException, InterruptedException {
        return Observations.run(client, "/api/v1/tasks/" + Endpoints.id(id) + "/events", () -> get(id), Task::getStatus, cancellation, options, observer);
    }
}
