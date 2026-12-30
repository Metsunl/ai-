package com.team.briefing.pipeline;

import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Normalizes feed URLs to the canonical form required by the contract's {@code news.url}:
 * <ul>
 *   <li>only {@code http}/{@code https}; scheme and ASCII host are lowercased;</li>
 *   <li>internationalized host names are converted to punycode (IDNA);</li>
 *   <li>userinfo, IPv6 literals, IPv4/numeric hosts, trailing-dot hosts and invalid DNS
 *       labels are rejected;</li>
 *   <li>default ports (80/443) and explicit valid ports 1-65535 are normalized;</li>
 *   <li>fragment and common tracking parameters ({@code utm_*}, {@code fbclid},
 *       {@code gclid}, ...) are removed; empty paths become {@code /}; non-ASCII path and
 *       query characters are percent-encoded;</li>
 *   <li>the final value is re-validated against the same regex as
 *       {@code v1.schema.json#/$defs/newsItem.properties.url}.</li>
 * </ul>
 */
public final class UrlNormalizer {

    /** Identical to contract/schemas/v1.schema.json#/$defs/newsItem.properties.url. */
    public static final Pattern SCHEMA_URL = Pattern.compile(
            "^https?://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*"
                    + "(?::(?:[1-9][0-9]{0,3}|[1-5][0-9]{4}|6[0-4][0-9]{3}|65[0-4][0-9]{2}|655[0-2][0-9]|6553[0-5]))?"
                    + "(?:[/?#][^\\s]*)?$");

    private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,5}");
    private static final Set<String> TRACKING_PARAMS = Set.of(
            "fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid", "igshid", "yclid",
            "_hsenc", "_hsmi", "mkt_tok", "spm");
    private static final String DUMMY_BASE = "http://placeholder.invalid";

    private UrlNormalizer() {
    }

    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String input = raw.strip();
        if (input.isEmpty()) {
            return Optional.empty();
        }
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return Optional.empty();
            }
        }
        int schemeSeparator = input.indexOf("://");
        if (schemeSeparator <= 0) {
            return Optional.empty();
        }
        String scheme = input.substring(0, schemeSeparator).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return Optional.empty();
        }
        String rest = input.substring(schemeSeparator + 3);
        int tailStart = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                tailStart = i;
                break;
            }
        }
        String authority = rest.substring(0, tailStart);
        String tail = rest.substring(tailStart);
        if (authority.isEmpty()) {
            return Optional.empty();
        }
        // Reject userinfo and IPv6 literal authority forms.
        if (authority.indexOf('@') >= 0 || authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
            return Optional.empty();
        }

        String host;
        String port = null;
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            host = authority.substring(0, colon);
            String portPart = authority.substring(colon + 1);
            if (host.indexOf(':') >= 0 || !DIGITS.matcher(portPart).matches()) {
                return Optional.empty();
            }
            int portNumber = Integer.parseInt(portPart);
            if (portNumber < 1 || portNumber > 65535) {
                return Optional.empty();
            }
            boolean defaultPort = (scheme.equals("http") && portNumber == 80)
                    || (scheme.equals("https") && portNumber == 443);
            port = defaultPort ? null : Integer.toString(portNumber);
        } else {
            host = authority;
        }
        if (host.isEmpty() || host.endsWith(".") || host.indexOf('%') >= 0) {
            return Optional.empty();
        }

        String asciiHost;
        try {
            asciiHost = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (asciiHost.isEmpty() || asciiHost.length() > 253
                || asciiHost.startsWith(".") || asciiHost.endsWith(".")) {
            return Optional.empty();
        }
        if (asciiHost.matches("^[0-9.]+$")) {
            // IPv4 literals and numeric-only hosts are not DNS host names.
            return Optional.empty();
        }
        for (String label : asciiHost.split("\\.", -1)) {
            if (!LABEL.matcher(label).matches()) {
                return Optional.empty();
            }
        }

        String tailAscii;
        URI tailUri;
        try {
            String encoded = new URI(DUMMY_BASE + (tail.isEmpty() ? "/" : tail)).toASCIIString();
            tailAscii = encoded.substring(DUMMY_BASE.length());
            tailUri = new URI(DUMMY_BASE + tailAscii);
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
        String path = tailUri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = stripTracking(tailUri.getRawQuery());
        String normalized = scheme + "://" + asciiHost + (port != null ? ":" + port : "")
                + path + (query != null ? "?" + query : "");
        return SCHEMA_URL.matcher(normalized).matches() ? Optional.of(normalized) : Optional.empty();
    }

    private static String stripTracking(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        String[] parts = rawQuery.split("&", -1);
        StringBuilder kept = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            int equals = part.indexOf('=');
            String rawName = equals >= 0 ? part.substring(0, equals) : part;
            String name;
            try {
                name = URLDecoder.decode(rawName, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException e) {
                name = rawName.toLowerCase(Locale.ROOT);
            }
            if (name.startsWith("utm_") || TRACKING_PARAMS.contains(name)) {
                continue;
            }
            if (kept.length() > 0) {
                kept.append('&');
            }
            kept.append(part);
        }
        return kept.length() == 0 ? null : kept.toString();
    }
}
