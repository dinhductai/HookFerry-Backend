package io.github.dinhductai.hookferry.management.admin;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * What the admin API shows of a saved destination (FR-51, M1-7): its host, and a display form that ends at the
 * authority. A path or query may hold credentials (Slack's path, a {@code ?key=} parameter), so neither ever leaves
 * Management again once saved: the destination is write-only.
 *
 * @param host the host, in lower case, with its port when it is not the scheme's default: {@code hooks.example.com},
 *     {@code localhost:8443}
 * @param display the scheme and that host, then {@code /…} when the URL has a path, a query or a fragment: {@code
 *     https://hooks.example.com/…}
 */
record DestinationDisplay(String host, String display) {

    /** Shown for a stored value that is not a URL, which the save-time check never lets in. */
    static final String UNREADABLE = "…";

    static DestinationDisplay of(String destinationUrl) {
        URI uri;
        try {
            uri = new URI(destinationUrl);
        } catch (URISyntaxException e) {
            return new DestinationDisplay(UNREADABLE, UNREADABLE);
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            return new DestinationDisplay(UNREADABLE, UNREADABLE);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port != -1 && port != defaultPort(scheme)) {
            host = host + ":" + port;
        }
        String path = uri.getRawPath();
        boolean more = (path != null && !path.isEmpty() && !path.equals("/"))
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null;
        return new DestinationDisplay(host, scheme + "://" + host + (more ? "/…" : "/"));
    }

    private static int defaultPort(String scheme) {
        return scheme.equals("https") ? 443 : 80;
    }
}
