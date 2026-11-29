package dev.orbitspace.sdk;

import java.net.URI;
import java.util.Locale;

final class Endpoints {
    private Endpoints() {}
    static URI secure(String value) {
        URI uri;
        try { uri = URI.create(value); } catch (RuntimeException e) { throw new IllegalArgumentException("Invalid endpoint"); }
        String host = uri.getHost();
        boolean loopback = host != null && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1"));
        if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null ||
            !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && loopback))) {
            throw new IllegalArgumentException("Endpoint requires HTTPS (HTTP is permitted only on loopback)");
        }
        safePath(uri);
        return uri;
    }
    static void safePath(URI uri) {
        String path = uri.getPath();
        if (path == null) path = "";
        if (path.contains("\\") || path.chars().anyMatch(c -> c < 32 || c == 127) ||
            path.toLowerCase(Locale.ROOT).matches(".*%[0-9a-f]{2}.*")) throw new IllegalArgumentException("Unsafe endpoint path");
        for (String segment : path.split("/", -1)) if (segment.equals(".") || segment.equals("..")) throw new IllegalArgumentException("Unsafe endpoint path");
    }
    static int port(URI uri) { return uri.getPort() == -1 ? (uri.getScheme().equals("https") ? 443 : 80) : uri.getPort(); }
    static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost()) && port(a) == port(b);
    }
    static boolean under(URI uri, URI origin, String prefix) {
        return sameOrigin(uri, origin) && (uri.getPath().equals(prefix) || uri.getPath().startsWith(prefix + "/"));
    }
    static String id(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,200}")) throw new IllegalArgumentException("Invalid resource identifier");
        return id;
    }
}
