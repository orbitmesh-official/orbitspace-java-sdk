package dev.orbitspace.sdk;

import dev.orbitspace.sdk.model.*;
import java.io.IOException;

/** Approval decisions are always explicit application actions. */
public final class Approvals {
    private final OrbitSpaceClient client;
    Approvals(OrbitSpaceClient client) { this.client = client; }
    public Approval get(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/approvals/" + Endpoints.id(id), null, Approval.class); }
    public Approval approve(String id, ApproveApprovalRequest body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/approvals/" + Endpoints.id(id) + "/approve", body, Approval.class); }
    public Approval deny(String id, DenyApprovalRequest body) throws IOException, InterruptedException { return client.request("POST", "/api/v1/approvals/" + Endpoints.id(id) + "/deny", body, Approval.class); }
}
