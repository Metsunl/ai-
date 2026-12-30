package com.team.briefing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.SourceStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Appends one JSONL line per generation job to
 * {@code <logs-dir>/run-YYYY-MM-DD.jsonl} (date by run start in Asia/Shanghai).
 *
 * <p>Only non-sensitive operational fields are recorded: job identifiers, trigger/status,
 * counts, token totals, source name/status/items/error and safe error summaries. Prompt
 * text, model responses, API keys, local tokens, RSS titles/bodies/URLs, todo text and
 * local paths are never written. Logging failures never affect job completion.</p>
 */
@Component
public class BriefingRunLogger {

    private static final Logger log = LoggerFactory.getLogger(BriefingRunLogger.class);
    private static final String FILE_PREFIX = "run-";
    private static final String FILE_SUFFIX = ".jsonl";

    private final BriefingProperties properties;
    private final ObjectMapper objectMapper;
    private final TimeService time;
    private final Object writeLock = new Object();

    public BriefingRunLogger(BriefingProperties properties, ObjectMapper objectMapper, TimeService time) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.time = time;
    }

    /**
     * Writes one run log line. {@code runStartedAt} selects the file date; {@code ts} and
     * error/status fields use the actual completion instant.
     */
    public void log(Instant runStartedAt, GenerationJob job, String status, Integer tokens,
            int rawItems, int dedupedItems, int newsCount, List<SourceStatus> sources,
            String error, Instant finishedAt, long durationMs) {
        try {
            ObjectNode line = objectMapper.createObjectNode();
            line.put("ts", time.format(finishedAt));
            line.put("job_id", job.id());
            line.put("trigger", job.trigger());
            line.put("date", job.date());
            if (job.slot() == null) {
                line.putNull("slot");
            } else {
                line.put("slot", job.slot());
            }
            line.put("status", status);
            line.put("duration_ms", Math.max(0L, durationMs));
            if (tokens == null) {
                line.putNull("tokens");
            } else {
                line.put("tokens", tokens);
            }
            line.put("raw_items", Math.max(0, rawItems));
            line.put("deduped_items", Math.max(0, dedupedItems));
            line.put("news_count", Math.max(0, newsCount));
            ArrayNode sourceArray = line.putArray("sources");
            if (sources != null) {
                for (SourceStatus source : sources) {
                    if (source == null) {
                        continue;
                    }
                    ObjectNode node = sourceArray.addObject();
                    node.put("name", source.name());
                    node.put("status", source.status());
                    if (source.items() == null) {
                        node.putNull("items");
                    } else {
                        node.put("items", source.items());
                    }
                    if (source.error() == null) {
                        node.putNull("error");
                    } else {
                        node.put("error", source.error());
                    }
                }
            }
            if (error == null) {
                line.putNull("error");
            } else {
                line.put("error", error);
            }
            String json = objectMapper.writeValueAsString(line);
            Path logsDir = properties.resolveLogsDir();
            Path file = logsDir.resolve(FILE_PREFIX + time.businessDate(runStartedAt) + FILE_SUFFIX);
            synchronized (writeLock) {
                Files.createDirectories(logsDir);
                Files.writeString(file, json + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            }
        } catch (IOException | RuntimeException e) {
            // Privacy: never log the file path or raw exception message (paths are local).
            log.error("Failed to write run log ({})", e.getClass().getSimpleName());
        }
    }
}
