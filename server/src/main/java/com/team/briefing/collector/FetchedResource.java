package com.team.briefing.collector;

import java.net.URI;

/**
 * Raw HTTP response body, its Content-Type header (used for charset detection) and the
 * final URI after any followed redirects (used as the base URI for relative feed links).
 */
public record FetchedResource(byte[] body, String contentType, URI uri) {
}
