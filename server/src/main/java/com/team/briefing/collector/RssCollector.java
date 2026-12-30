package com.team.briefing.collector;

import com.team.briefing.config.BriefingProperties;
import com.team.briefing.service.TimeService;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.stereotype.Component;

/**
 * Collects RSS 2.0 / RSS 1.0 (RDF) and Atom feeds with jsoup's XML parser.
 *
 * <p>Only feed metadata is used ({@code title}, {@code link}/{@code href},
 * {@code description}/{@code summary}/{@code content}, {@code pubDate}/{@code published}/
 * {@code updated}); article pages are never fetched. A feed is fetched concurrently with
 * the other configured feeds and every failure is isolated: {@code fetch} never throws and
 * returns a safe error category ({@code timeout}, {@code http <status>}, {@code parse error},
 * {@code network error}, {@code response too large}). Collection is complete once HTTP and
 * XML parsing finish; time-window filtering, URL normalization, dedupe and truncation are
 * done by {@code PipelineService}.</p>
 */
@Component
public class RssCollector {

    static final String ACCEPT_FEED =
            "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8, */*;q=0.5";

    private static final Pattern CHARSET_PARAM =
            Pattern.compile("charset\\s*=\\s*\"?([A-Za-z0-9._-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern XML_ENCODING =
            Pattern.compile("encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final List<DateTimeFormatter> FALLBACK_DATE_FORMATTERS = List.of(
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss zzz", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss Z", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm Z", Locale.ENGLISH));

    private final HttpFetcher http;
    private final ExecutorService executor;

    public RssCollector(HttpFetcher http) {
        this.http = http;
        this.executor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "briefing-rss");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /**
     * Fetches all configured feeds concurrently. The returned list preserves the configured
     * order; entries with a blank name or URL are ignored.
     */
    public List<SourceFetchResult> collectAll(List<BriefingProperties.RssSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        List<BriefingProperties.RssSource> valid = new ArrayList<>();
        for (BriefingProperties.RssSource source : sources) {
            if (source != null && !isBlank(source.getName()) && !isBlank(source.getUrl())) {
                valid.add(source);
            }
        }
        List<CompletableFuture<SourceFetchResult>> futures = new ArrayList<>(valid.size());
        for (BriefingProperties.RssSource source : valid) {
            String name = source.getName().trim();
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return fetch(source);
                } catch (RuntimeException e) {
                    // Isolate unexpected failures; never propagate to sibling sources.
                    return SourceFetchResult.error(name, "parse error");
                }
            }, executor));
        }
        List<SourceFetchResult> results = new ArrayList<>(valid.size());
        for (int i = 0; i < futures.size(); i++) {
            String name = valid.get(i).getName().trim();
            try {
                SourceFetchResult result = futures.get(i).join();
                results.add(result != null ? result : SourceFetchResult.error(name, "network error"));
            } catch (RuntimeException e) {
                results.add(SourceFetchResult.error(name, "network error"));
            }
        }
        return results;
    }

    /** Fetches and parses one feed. Never throws; failures are returned as error results. */
    public SourceFetchResult fetch(BriefingProperties.RssSource source) {
        String name = source == null || source.getName() == null ? "" : source.getName().trim();
        String url = source == null || source.getUrl() == null ? "" : source.getUrl().trim();
        if (name.isEmpty() || url.isEmpty()) {
            return SourceFetchResult.error(name.isEmpty() ? "unknown" : name, "network error");
        }
        try {
            CollectorResult<FetchedResource> fetched = http.get(url, ACCEPT_FEED);
            if (!fetched.success()) {
                return SourceFetchResult.error(name, fetched.error());
            }
            // Relative Atom links are resolved against the final URI after redirects.
            String baseUrl = fetched.value().uri() != null ? fetched.value().uri().toString() : url;
            List<CollectedItem> items = parseFeed(fetched.value(), baseUrl, name);
            return SourceFetchResult.ok(name, items);
        } catch (FeedParseException e) {
            return SourceFetchResult.error(name, "parse error");
        } catch (RuntimeException e) {
            // Unexpected parser/socket failure: report a safe category only.
            return SourceFetchResult.error(name, "parse error");
        }
    }

    private List<CollectedItem> parseFeed(FetchedResource resource, String feedUrl, String sourceName)
            throws FeedParseException {
        String xml = decode(resource);
        if (xml.isBlank()) {
            throw new FeedParseException();
        }
        Document document;
        try {
            document = Jsoup.parse(xml, "", Parser.xmlParser());
        } catch (RuntimeException e) {
            throw new FeedParseException();
        }
        Element root = document.children().isEmpty() ? null : document.children().first();
        if (root == null) {
            throw new FeedParseException();
        }
        String rootName = root.tagName().toLowerCase(Locale.ROOT);
        boolean atom = rootName.equals("feed") || rootName.endsWith(":feed");
        boolean rss = rootName.equals("rss") || rootName.endsWith(":rss")
                || rootName.equals("rdf") || rootName.endsWith(":rdf");
        if (!atom && !rss) {
            throw new FeedParseException();
        }

        String entryTag = atom ? "entry" : "item";
        List<CollectedItem> items = new ArrayList<>();
        for (Element element : document.getAllElements()) {
            String tag = element.tagName().toLowerCase(Locale.ROOT);
            if (!tag.equals(entryTag) && !tag.endsWith(":" + entryTag)) {
                continue;
            }
            CollectedItem item = atom
                    ? parseAtomEntry(element, feedUrl, sourceName)
                    : parseRssItem(element, sourceName);
            if (item != null) {
                items.add(item);
            }
        }
        return items;
    }

    private CollectedItem parseRssItem(Element entry, String sourceName) {
        String title = firstNonBlank(textOf(entry, "title"));
        String link = firstNonBlank(textOf(entry, "link"));
        if (link.isEmpty()) {
            String guid = textOf(entry, "guid");
            if (guid.regionMatches(true, 0, "http://", 0, 7)
                    || guid.regionMatches(true, 0, "https://", 0, 8)) {
                link = guid;
            }
        }
        String summary = firstNonBlank(
                textOf(entry, "description"),
                textOf(entry, "encoded"),
                textOf(entry, "summary"),
                textOf(entry, "content"));
        String dateRaw = firstNonBlank(
                textOf(entry, "pubDate"),
                textOf(entry, "date"),
                textOf(entry, "published"),
                textOf(entry, "updated"));
        return new CollectedItem(sourceName, title, link, summary, parsePublished(dateRaw));
    }

    private CollectedItem parseAtomEntry(Element entry, String feedUrl, String sourceName) {
        String title = firstNonBlank(textOf(entry, "title"));
        String link = "";
        for (Element child : entry.children()) {
            String tag = child.tagName().toLowerCase(Locale.ROOT);
            if (!tag.equals("link") && !tag.endsWith(":link")) {
                continue;
            }
            String rel = child.attr("rel").trim().toLowerCase(Locale.ROOT);
            if (!rel.isEmpty() && !rel.equals("alternate")) {
                continue;
            }
            String href = child.attr("href").trim();
            if (!href.isEmpty()) {
                link = resolveLink(feedUrl, href);
                break;
            }
        }
        String summary = firstNonBlank(textOf(entry, "summary"), textOf(entry, "content"));
        String dateRaw = firstNonBlank(
                textOf(entry, "published"),
                textOf(entry, "updated"),
                textOf(entry, "issued"),
                textOf(entry, "modified"));
        return new CollectedItem(sourceName, title, link, summary, parsePublished(dateRaw));
    }

    /** Returns the trimmed text of the first direct child matching one of the tag names. */
    private static String textOf(Element parent, String... names) {
        for (String name : names) {
            for (Element child : parent.children()) {
                String tag = child.tagName().toLowerCase(Locale.ROOT);
                if (tag.equals(name.toLowerCase(Locale.ROOT)) || tag.endsWith(":" + name.toLowerCase(Locale.ROOT))) {
                    String text = child.text();
                    if (text != null && !text.isBlank()) {
                        return text.trim();
                    }
                }
            }
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String resolveLink(String feedUrl, String href) {
        try {
            return URI.create(feedUrl).resolve(href).toString();
        } catch (RuntimeException e) {
            return href;
        }
    }

    private static String decode(FetchedResource resource) {
        byte[] body = resource.body() == null ? new byte[0] : resource.body();
        Charset charset = detectCharset(body, resource.contentType());
        String text = new String(body, charset);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

    private static Charset detectCharset(byte[] body, String contentType) {
        if (contentType != null) {
            Matcher matcher = CHARSET_PARAM.matcher(contentType);
            if (matcher.find()) {
                Charset charset = safeCharset(matcher.group(1));
                if (charset != null) {
                    return charset;
                }
            }
        }
        if (body.length >= 3 && (body[0] & 0xFF) == 0xEF && (body[1] & 0xFF) == 0xBB && (body[2] & 0xFF) == 0xBF) {
            return StandardCharsets.UTF_8;
        }
        String head = new String(body, 0, Math.min(body.length, 256), StandardCharsets.ISO_8859_1);
        Matcher matcher = XML_ENCODING.matcher(head);
        if (matcher.find()) {
            Charset charset = safeCharset(matcher.group(1));
            if (charset != null) {
                return charset;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset safeCharset(String name) {
        try {
            return Charset.forName(name.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Parses RFC 1123/822 and ISO-8601 feed timestamps; returns null when unparseable. */
    static Instant parsePublished(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.strip();
        if (value.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            // try next format
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // try next format
        }
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            // try next format
        }
        for (DateTimeFormatter formatter : FALLBACK_DATE_FORMATTERS) {
            try {
                return ZonedDateTime.parse(value, formatter).toInstant();
            } catch (DateTimeParseException ignored) {
                // try next format
            }
        }
        try {
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(TimeService.BUSINESS_ZONE).toInstant();
        } catch (DateTimeParseException ignored) {
            // try next format
        }
        try {
            return LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
                    .atStartOfDay(TimeService.BUSINESS_ZONE).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static final class FeedParseException extends Exception {
        FeedParseException() {
            super(null, null, false, false);
        }
    }
}
