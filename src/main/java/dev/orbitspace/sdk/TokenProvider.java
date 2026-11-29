package dev.orbitspace.sdk;

import java.io.IOException;

/** Supplies a backend API Token or an externally managed short-lived access token. */
@FunctionalInterface
public interface TokenProvider {
    String token() throws IOException, InterruptedException;
}
