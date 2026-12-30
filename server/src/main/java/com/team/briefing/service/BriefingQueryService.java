package com.team.briefing.service;

import com.team.briefing.domain.BriefingLatestData;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.LastAttempt;
import com.team.briefing.domain.SnapshotCandidate;
import com.team.briefing.domain.SnapshotSource;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Implements {@code GET /api/briefing/latest} selection semantics.
 */
@Service
public class BriefingQueryService {

    private final BriefingRepository briefingRepository;
    private final BriefingVersionRepository versionRepository;
    private final JobRepository jobRepository;
    private final ObjectMapper objectMapper;
    private final TimeService time;

    public BriefingQueryService(BriefingRepository briefingRepository,
            BriefingVersionRepository versionRepository,
            JobRepository jobRepository,
            ObjectMapper objectMapper,
            TimeService time) {
        this.briefingRepository = briefingRepository;
        this.versionRepository = versionRepository;
        this.jobRepository = jobRepository;
        this.objectMapper = objectMapper;
        this.time = time;
    }

    public BriefingLatestData getLatest() {
        BriefingSnapshot snapshot = findLatestReadySnapshot();
        GenerationJob latestJob = jobRepository.findLatest().orElse(null);
        LastAttempt lastAttempt = latestJob == null ? null
                : new LastAttempt(latestJob.status(), latestJob.finishedAt(), latestJob.error());
        boolean stale = snapshot != null && lastAttempt != null && "failed".equals(lastAttempt.status());
        return new BriefingLatestData(snapshot, stale, lastAttempt);
    }

    /**
     * Picks the newest ready snapshot across automatic briefings and manual versions:
     * generated_at descending; when equal, manual wins over automatic; within the same
     * kind, the larger id wins.
     */
    private BriefingSnapshot findLatestReadySnapshot() {
        List<SnapshotCandidate> candidates = new ArrayList<>();
        candidates.addAll(briefingRepository.findReadyCandidates());
        candidates.addAll(versionRepository.findReadyCandidates());

        SnapshotCandidate best = null;
        Instant bestInstant = null;
        for (SnapshotCandidate candidate : candidates) {
            Instant instant = time.parseTimestamp(candidate.generatedAt());
            if (best == null || isBetter(candidate, instant, best, bestInstant)) {
                best = candidate;
                bestInstant = instant;
            }
        }
        if (best == null) {
            return null;
        }
        String payload = (best.source() == SnapshotSource.MANUAL
                ? versionRepository.findById(best.id()).map(BriefingVersionRepository.VersionRow::payload)
                : briefingRepository.findById(best.id()).map(BriefingRepository.SnapshotRow::payload))
                .orElseThrow(() -> new IllegalStateException("Ready snapshot disappeared while reading latest"));
        try {
            return objectMapper.readValue(payload, BriefingSnapshot.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored snapshot is not valid JSON", e);
        }
    }

    private static boolean isBetter(SnapshotCandidate candidate, Instant candidateInstant,
            SnapshotCandidate currentBest, Instant currentBestInstant) {
        int byTime = candidateInstant.compareTo(currentBestInstant);
        if (byTime != 0) {
            return byTime > 0;
        }
        if (candidate.source() != currentBest.source()) {
            return candidate.source() == SnapshotSource.MANUAL;
        }
        return candidate.id() > currentBest.id();
    }
}
