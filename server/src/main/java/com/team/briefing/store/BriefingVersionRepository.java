package com.team.briefing.store;

import com.team.briefing.domain.SnapshotCandidate;
import com.team.briefing.domain.SnapshotSource;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Manual refresh briefing versions. */
@Repository
public class BriefingVersionRepository {

    private static final String COLUMNS =
            "id, job_id, status, generated_at, payload, tokens, last_error";

    private final JdbcTemplate jdbc;

    private final RowMapper<VersionRow> rowMapper = (rs, rowNum) -> {
        long jobId = rs.getLong("job_id");
        Long nullableJobId = rs.wasNull() ? null : jobId;
        return new VersionRow(
                rs.getLong("id"),
                nullableJobId,
                rs.getString("status"),
                rs.getString("generated_at"),
                rs.getString("payload"),
                rs.getString("tokens"),
                rs.getString("last_error"));
    };

    public BriefingVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(VersionRow row) {
        return JdbcSupport.insertAndReturnId(jdbc,
                "INSERT INTO briefing_versions (job_id, status, generated_at, payload, tokens, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                row.jobId(), row.status(), row.generatedAt(), row.payload(), row.tokens(), row.lastError());
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class);
        return count == null ? 0L : count;
    }

    public List<SnapshotCandidate> findReadyCandidates() {
        return jdbc.query(
                "SELECT id, generated_at FROM briefing_versions "
                        + "WHERE status = 'ready' AND generated_at IS NOT NULL AND payload IS NOT NULL",
                (rs, rowNum) -> new SnapshotCandidate(
                        SnapshotSource.MANUAL, rs.getLong("id"), rs.getString("generated_at")));
    }

    public Optional<VersionRow> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM briefing_versions WHERE id = ?", rowMapper, id)
                .stream().findFirst();
    }

    /**
     * Internal persistence row. {@code payload} holds the serialized manual snapshot JSON
     * (including slot=null); {@code tokens} is NULL in 8.2; {@code lastError} is the
     * failure summary for failed rows.
     */
    public record VersionRow(
            long id,
            Long jobId,
            String status,
            String generatedAt,
            String payload,
            String tokens,
            String lastError) {
    }
}
