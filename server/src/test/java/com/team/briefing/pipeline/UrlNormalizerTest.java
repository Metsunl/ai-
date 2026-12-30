package com.team.briefing.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.IDN;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class UrlNormalizerTest {

    private static String normalize(String raw) {
        return UrlNormalizer.normalize(raw).orElseThrow(() -> new AssertionError("expected valid URL: " + raw));
    }

    @Test
    void normalizesValidHttpUrls() {
        assertEquals("https://example.com/", normalize("https://example.com"));
        assertEquals("https://example.com/a?b=1", normalize("https://example.com/a?b=1#c"));
        assertEquals("https://example.com/Path?b=1",
                normalize("HTTPS://EXAMPLE.COM:443/Path?utm_source=x&b=1&fbclid=abc&gclid=z#frag"));
        assertEquals("http://example.com/a", normalize("http://example.com:80/a"));
        assertEquals("http://example.com:8080/a", normalize("http://example.com:8080/a"));
        assertEquals("https://example.com:1/a", normalize("https://example.com:1/a"));
        assertEquals("https://example.com:65535/a", normalize("https://example.com:65535/a"));
        assertEquals("https://sub.example.co.uk:8443/a", normalize("https://sub.example.co.uk:8443/a"));
        assertEquals("https://xn--fiqs8s/", normalize("https://xn--fiqs8s/"));
        assertEquals("https://example.com/a", normalize("  https://example.com/a  "));
        assertEquals("https://example.com/a?keep=1&keep=2",
                normalize("https://example.com/a?utm_medium=x&UTM_SOURCE=y&keep=1&keep=2"));
        assertEquals("https://example.com/a", normalize("https://example.com/a?utm_source=x&fbclid=y#frag"));
        assertEquals("https://example.com/", normalize("https://example.com/?"));
        assertEquals("https://example.com/a?x=1&y=2", normalize("https://example.com/a?&x=1&&y=2&"));
        // Percent-encoded characters and query values are preserved.
        assertEquals("https://example.com/a%20b?q=a%26b",
                normalize("https://example.com/a%20b?q=a%26b"));
    }

    @Test
    void convertsIdnHostsAndEncodesNonAsciiPathAndQuery() {
        String asciiHost = IDN.toASCII("例子.测试").toLowerCase();
        assertEquals("https://" + asciiHost + "/%E6%96%B0%E9%97%BB?q=%E6%B5%8B%E8%AF%95",
                normalize("https://例子.测试/新闻?q=测试#片段"));
    }

    @Test
    void rejectsUnsafeOrInvalidUrls() {
        List<String> invalid = List.of(
                "",
                "   ",
                "https://",
                "https://??.??/a",
                "//example.com/a",
                "ftp://example.com/a",
                "javascript:alert(1)",
                "mailto:user@example.com",
                "https://example.com:0/a",
                "https://example.com:65536/a",
                "https://example.com:99999/a",
                "https://example.com:/a",
                "https://example.com:abc/a",
                "https://[2001:db8::1]/a",
                "https://user:pass@example.com/a",
                "https://user@example.com/a",
                "https://example.com./a",
                "https://exa mple.com/a",
                "https://example.com/a b",
                "https://example.com/a\nb",
                "http://-bad.example/a",
                "http://bad-.example/a",
                "https://a..b/c",
                "https://.example.com/a",
                "http://127.0.0.1/a",
                "http://192.168.1.1:8080/a",
                "https://example.com\\a",
                "relative/path",
                "https://example.com/%zz",
                "https://exa%6dple.com/a");
        assertTrue(UrlNormalizer.normalize(null).isEmpty());
        for (String raw : invalid) {
            assertTrue(UrlNormalizer.normalize(raw).isEmpty(), "should reject: " + raw);
        }
    }

    @Test
    void outputsMatchContractSchemaAndAreIdempotent() {
        List<String> raws = List.of(
                "https://example.com",
                "https://example.com/a?b=1#c",
                "HTTPS://EXAMPLE.COM:443/Path?utm_source=x&b=1",
                "http://example.com:8080/a",
                "https://sub.example.co.uk:8443/a",
                "https://xn--fiqs8s/",
                "https://example.com:1/a",
                "https://example.com:65535/a",
                "https://例子.测试/新闻?q=测试");
        for (String raw : raws) {
            Optional<String> normalized = UrlNormalizer.normalize(raw);
            assertTrue(normalized.isPresent(), "should accept: " + raw);
            String value = normalized.get();
            assertTrue(UrlNormalizer.SCHEMA_URL.matcher(value).matches(), "schema mismatch: " + value);
            assertTrue(!value.contains("#"), "fragment must be removed: " + value);
            assertEquals(value, UrlNormalizer.normalize(value).orElseThrow(), "must be idempotent");
        }
    }
}
