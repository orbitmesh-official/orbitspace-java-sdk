package dev.orbitspace.sdk;

/** A normalized API failure. Credentials and raw error bodies are never part of its message. */
public final class ApiError extends RuntimeException {
    private final int status;
    private final String code;
    private final String requestId;
    public ApiError(int status, String code, String requestId) {
        super("OrbitSpace API request failed (HTTP " + status + ")");
        this.status = status; this.code = code; this.requestId = requestId;
    }
    public int status() { return status; }
    /** Semantic text code/reason; status() reports the HTTP status. */
    public String code() { return code; }
    public String requestId() { return requestId; }
}
