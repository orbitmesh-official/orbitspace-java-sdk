import dev.orbitspace.sdk.*;
import dev.orbitspace.sdk.model.*;
import java.time.Duration;

/** Backend example: no credentials or document contents are printed. */
public final class TaskExample {
    static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name);
        return value;
    }
    public static void main(String[] args) throws Exception {
        OrbitSpaceClient client = OrbitSpaceClient.builder()
            .baseUrl("https://api.orbitspace.dev")
            .tenantId(required("ORBITSPACE_TENANT_ID"))
            .token(required("ORBITSPACE_API_TOKEN"))
            .build();
        Task task = client.tasks().create(new CreateTaskRequest()
            .workspaceId(required("ORBITSPACE_WORKSPACE_ID"))
            .workspaceAgentBindingId(required("ORBITSPACE_BINDING_ID"))
            .input("Summarize the supplied document.")
            .idempotencyKey(required("ORBITSPACE_JOB_KEY")));
        if (task.getId() == null) throw new IllegalStateException("Task receipt has no ID");
        try (Cancellation cancellation = Cancellation.after(Duration.ofMinutes(10))) {
            OrbitSpaceClient.Observation<Task> result = client.tasks().waitFor(task.getId(), cancellation);
            System.out.println(task.getId() + " " + result.state());
            // waiting_input / waiting_approval / paused require explicit handling.
        }
    }
}
