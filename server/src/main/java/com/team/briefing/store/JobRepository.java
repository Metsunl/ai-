package com.team.briefing.store;

import com.team.briefing.domain.GenerationJob;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JobRepository {

    private static final String COLUMNS =
            "id, date, slot, trigger, status, created_at, finished_at, error";

    private final JdbcTemplate jdbc;

    private final RowMapper<GenerationJob> rowMapper = (rs, rowNum) -> new GenerationJob(
            rs.getLong("id"),
            rs.getString("date"),
            rs.getString("slot"),
            rs.getString("trigger"),
            rs.getString("status"),
            rs.getString("created_at"),
            rs.getString("finished_at"),
            rs.getString("error"));

    public JobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(GenerationJob job) {
        return JdbcSupport.insertAndReturnId(jdbc,
                "INSERT INTO generation_jobs (date, slot, trigger, status, created_at, finished_at, error) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                job.date(), job.slot(), job.trigger(), job.status(), job.createdAt(), job.finishedAt(), job.error());
    }

    /** Atomically inserts a queued job; the unique active-job index rejects a second active row. */
    public long insertQueued(String date, String slot, String trigger, String createdAt) {
        return JdbcSupport.insertAndReturnId(jdbc,
                "INSERT INTO generation_jobs (date, slot, trigger, status, created_at, finished_at, error) "
                        + "VALUES (?, ?, ?, 'queued', ?, NULL, NULL)",
                date, slot, trigger, createdAt);
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class);
        return count == null ? 0L : count;
    }

    public boolean existsActive() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM generation_jobs WHERE status IN ('queued', 'running')", Long.class);
        return count != null && count > 0;
    }

    public int markRunning(long id) {
        return jdbc.update("UPDATE generation_jobs SET status = 'running' WHERE id = ? AND status = 'queued'", id);
    }

    public int markSucceeded(long id, String finishedAt) {
        return jdbc.update(
                "UPDATE generation_jobs SET status = 'succeeded', finished_at = ?, error = NULL "
                        + "WHERE id = ? AND status = 'running'",
                finishedAt, id);
    }

    public int markFailed(long id, String finishedAt, String error) {
        return jdbc.update(
                "UPDATE generation_jobs SET status = 'failed', finished_at = ?, error = ? "
                        + "WHERE id = ? AND status IN ('queued', 'running')",
                finishedAt, error, id);
    }

    /** Marks any job left queued/running by a previous process as failed. */
    public int failActive(String finishedAt, String error) {
        return jdbc.update(
                "UPDATE generation_jobs SET status = 'failed', finished_at = ?, error = ? "
                        + "WHERE status IN ('queued', 'running')",
                finishedAt, error);
    }

    public Optional<GenerationJob> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM generation_jobs WHERE id = ?", rowMapper, id)
                .stream().findFirst();
    }

    /** Most recently created job: created_at descending, then id descending. */
    public Optional<GenerationJob> findLatest() {
        return jdbc.query("SELECT " + COLUMNS + " FROM generation_jobs "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1", rowMapper)
                .stream().findFirst();
    }
}
