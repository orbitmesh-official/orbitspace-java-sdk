package dev.orbitspace.sdk;

import dev.orbitspace.sdk.model.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Authorized artifact receipts and bounded, atomic, checksum-verified downloads. */
public final class Artifacts {
    private final OrbitSpaceClient client;
    private final HttpClient downloadHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    Artifacts(OrbitSpaceClient client) { this.client = client; }
    public Artifact get(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/artifacts/" + Endpoints.id(id), null, Artifact.class); }
    public ArtifactDownload downloadReceipt(String id) throws IOException, InterruptedException { return client.request("GET", "/api/v1/artifacts/" + Endpoints.id(id) + "/download", null, ArtifactDownload.class); }
    public record Destination(String origin, String pathPrefix) {
        public Destination {
            URI value = Endpoints.secure(origin);
            if (value.getRawQuery() != null || !(value.getPath().isEmpty() || value.getPath().equals("/")) || pathPrefix == null || !pathPrefix.startsWith("/") || pathPrefix.contains("?") || pathPrefix.contains("#")) throw new IllegalArgumentException("Invalid artifact destination");
            Endpoints.safePath(URI.create(origin.replaceAll("/+$", "") + pathPrefix));
        }
    }
    public record DownloadOptions(long maxBytes, List<Destination> destinations) {
        public DownloadOptions { if (maxBytes < 1) throw new IllegalArgumentException("A download byte limit is required"); destinations = List.copyOf(destinations); }
        public static DownloadOptions apiOnly(long maxBytes) { return new DownloadOptions(maxBytes, List.of()); }
    }
    public record DownloadResult(long sizeBytes, String sha256, String contentType) {}
    /** Default stack traces redact capability URLs. Explicit diagnostics are opt-in. */
    public static final class DownloadTransportException extends IOException {
        private final Throwable diagnostics;
        DownloadTransportException(Throwable diagnostics) { super("Artifact transport failed"); this.diagnostics = diagnostics; }
        public Throwable diagnostics() { return diagnostics; }
    }
    public DownloadResult downloadFile(String id, Path destination, DownloadOptions options, Cancellation cancellation) throws IOException, InterruptedException {
        ArtifactDownload receipt = client.cancellable(cancellation, () -> downloadReceipt(id));
        return downloadFile(receipt, destination, options, cancellation);
    }
    public DownloadResult downloadFile(ArtifactDownload receipt, Path destination, DownloadOptions options, Cancellation cancellation) throws IOException, InterruptedException {
        cancellation.check();
        String declared = receipt.getSizeBytes(), checksum = receipt.getChecksumSha256();
        long size;
        try {
            if (declared == null || !declared.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            size = Long.parseLong(declared);
        } catch (RuntimeException failure) { throw new IllegalArgumentException("Invalid artifact size"); }
        if (size > options.maxBytes || checksum == null || !checksum.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid or oversized artifact receipt");
        if (receipt.getExpiresAt() == null || !Instant.now().isBefore(receipt.getExpiresAt().toInstant())) throw new IllegalArgumentException("Artifact receipt expired or has no expiry");
        URI url = Endpoints.secure(receipt.getUrl());
        List<Destination> destinations = options.destinations.isEmpty()
            ? List.of(new Destination(client.base.getScheme() + "://" + client.base.getRawAuthority(), client.http.prefix + "/artifact-downloads")) : options.destinations;
        boolean allowed = destinations.stream().anyMatch(d -> Endpoints.under(url, Endpoints.secure(d.origin), d.pathPrefix.replaceAll("/+$", "")));
        if (!allowed) throw new IllegalArgumentException("Artifact destination is not allowed");
        Path parent = destination.toAbsolutePath().getParent();
        Path staging;
        try { staging = Files.createTempFile(parent, ".orbitspace-download-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException unsupported) { staging = Files.createTempFile(parent, ".orbitspace-download-", ".tmp"); }
        try {
            HttpRequest request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(30)).header("Accept", "*/*").GET().build();
            CompletableFuture<HttpResponse<InputStream>> pending = downloadHttp.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            try (Cancellation.Hook headerHook = cancellation.register(() -> pending.cancel(true))) {
                HttpResponse<InputStream> response;
                try { response = pending.get(); }
                catch (ExecutionException failure) { throw new DownloadTransportException(failure.getCause()); }
                catch (CancellationException failure) { cancellation.check(); throw new IOException("Download cancelled"); }
                try (InputStream input = response.body(); Cancellation.Hook bodyHook = cancellation.register(input::close);
                        FileChannel file = FileChannel.open(staging, StandardOpenOption.WRITE)) {
                    if (response.statusCode() != 200) throw new IOException("Artifact download rejected (HTTP " + response.statusCode() + ")");
                    if (response.headers().firstValueAsLong("Content-Length").orElse(size) > size) throw new IOException("Artifact content length exceeds receipt");
                    MessageDigest digest;
                    try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
                    byte[] bytes = new byte[8192];
                    long count = 0;
                    for (int n; (n = input.read(bytes)) != -1;) {
                        cancellation.check();
                        if (n > size - count) throw new IOException("Artifact size exceeds receipt");
                        count += n; digest.update(bytes, 0, n);
                        ByteBuffer chunk = ByteBuffer.wrap(bytes, 0, n);
                        while (chunk.hasRemaining()) file.write(chunk);
                    }
                    String actual = HexFormat.of().formatHex(digest.digest());
                    if (count != size || !MessageDigest.isEqual(actual.getBytes(java.nio.charset.StandardCharsets.US_ASCII), checksum.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) throw new IOException("Artifact size or checksum mismatch");
                    file.force(true);
                    cancellation.check();
                    // Close before atomic replacement, including on Windows.
                    file.close();
                    Files.move(staging, destination.toAbsolutePath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    return new DownloadResult(count, actual, response.headers().firstValue("Content-Type").orElse("application/octet-stream"));
                } catch (IOException failure) {
                    cancellation.check();
                    if (failure instanceof DownloadTransportException) throw failure;
                    throw new DownloadTransportException(failure);
                }
            } finally { if (!pending.isDone()) pending.cancel(true); }
        } finally { Files.deleteIfExists(staging); }
    }
}
