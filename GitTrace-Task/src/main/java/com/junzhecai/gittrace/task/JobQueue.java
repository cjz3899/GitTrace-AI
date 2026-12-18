package com.junzhecai.gittrace.task;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

public final class JobQueue {

    private static final String ACTIVE = "state IN ('QUEUED', 'RUNNING')";
    private static final String LEASE = """
            id = ? AND state = 'RUNNING' AND lease_token = ? AND lease_until > clock_timestamp()
            """;
    private static final int MAX_ACTIVE = 1_000;
    private final JdbcTemplate jdbc;

    public JobQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Job enqueue(UUID repositoryId, String type) {
        Job active = active(repositoryId);
        if (active != null) {
            return active;
        }
        jdbc.queryForList("SELECT pg_advisory_xact_lock(98302713)");
        Integer count = jdbc.queryForObject("SELECT count(*) FROM gittrace.task_job WHERE " + ACTIVE, Integer.class);
        if (count != null && count >= MAX_ACTIVE) {
            throw new QueueFull();
        }
        return first(jdbc.query("""
                INSERT INTO gittrace.task_job(id, repo_id, type, state)
                VALUES (?, ?, ?, 'QUEUED') RETURNING *
                """, this::map, UUID.randomUUID(), repositoryId, type));
    }

    public Job get(UUID id) {
        return first(jdbc.query("SELECT * FROM gittrace.task_job WHERE id = ?", this::map, id));
    }

    public Job active(UUID repositoryId) {
        return first(jdbc.query("SELECT * FROM gittrace.task_job WHERE repo_id = ? AND " + ACTIVE,
                this::map, repositoryId));
    }

    public Job latest(UUID repositoryId) {
        return first(jdbc.query("""
                SELECT * FROM gittrace.task_job WHERE repo_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 1
                """, this::map, repositoryId));
    }

    public Lease claim() {
        UUID token = UUID.randomUUID();
        Job job = first(jdbc.query("""
                WITH candidate AS (
                    SELECT id FROM gittrace.task_job
                    WHERE attempts < max_attempts
                      AND ((state = 'QUEUED' AND available_at <= clock_timestamp())
                           OR (state = 'RUNNING' AND lease_until <= clock_timestamp()))
                    ORDER BY available_at, id
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE gittrace.task_job job
                SET state = 'RUNNING', attempts = attempts + 1, version = version + 1,
                    phase = 'FETCHING', lease_token = ?, lease_until = clock_timestamp() + interval '1 minute',
                    error_code = NULL, retryable = false
                FROM candidate WHERE job.id = candidate.id RETURNING job.*
                """, this::map, token));
        return job == null ? null : new Lease(job, token);
    }

    public List<Job> expireExhausted() {
        return jdbc.query("""
                WITH expired AS (
                    SELECT id FROM gittrace.task_job
                    WHERE state = 'RUNNING' AND attempts >= max_attempts AND lease_until <= clock_timestamp()
                    ORDER BY lease_until, id FOR UPDATE SKIP LOCKED LIMIT 32
                )
                UPDATE gittrace.task_job job
                SET state = 'FAILED', phase = 'FAILED', lease_token = NULL, lease_until = NULL,
                    retryable = true, error_code = 'LEASE_EXPIRED', version = version + 1
                FROM expired WHERE job.id = expired.id RETURNING job.*
                """, this::map);
    }

    public boolean renew(Lease lease) {
        return jdbc.update("UPDATE gittrace.task_job SET lease_until = clock_timestamp() + interval '1 minute' WHERE "
                + LEASE, lease.job().id(), lease.token()) == 1;
    }

    public void fence(Lease lease) {
        var rows = jdbc.queryForList("SELECT id FROM gittrace.task_job WHERE " + LEASE + " FOR UPDATE",
                UUID.class, lease.job().id(), lease.token());
        if (rows.isEmpty()) {
            throw new LeaseLost();
        }
    }

    public void phase(Lease lease, String phase) {
        requireUpdate(jdbc.update("UPDATE gittrace.task_job SET phase = ?, version = version + 1 WHERE " + LEASE,
                phase, lease.job().id(), lease.token()));
    }

    public void succeed(Lease lease, long revision, boolean changed) {
        requireUpdate(jdbc.update("""
                UPDATE gittrace.task_job SET state = 'SUCCEEDED', phase = 'DONE',
                    lease_token = NULL, lease_until = NULL, result_revision = ?, changed = ?,
                    error_code = NULL, retryable = false, version = version + 1
                WHERE
                """ + LEASE, revision, changed, lease.job().id(), lease.token()));
    }

    public boolean fail(Lease lease, String errorCode, boolean retryable) {
        boolean terminal = !retryable || lease.job().attempts() >= lease.job().maxAttempts();
        requireUpdate(jdbc.update("""
                UPDATE gittrace.task_job SET state = ?, phase = ?, lease_token = NULL, lease_until = NULL,
                    error_code = ?, retryable = ?, available_at = clock_timestamp() + (? * interval '1 second'),
                    version = version + 1 WHERE
                """ + LEASE, terminal ? "FAILED" : "QUEUED", terminal ? "FAILED" : "RETRY_WAIT",
                errorCode, retryable, 5 * lease.job().attempts(), lease.job().id(), lease.token()));
        return terminal;
    }

    private void requireUpdate(int rows) {
        if (rows != 1) {
            throw new LeaseLost();
        }
    }

    private Job map(ResultSet rs, int row) throws SQLException {
        return new Job(rs.getObject("id", UUID.class), rs.getObject("repo_id", UUID.class), rs.getString("type"),
                rs.getString("state"), rs.getString("phase"), rs.getInt("attempts"), rs.getInt("max_attempts"),
                rs.getLong("version"), rs.getBoolean("retryable"), rs.getString("error_code"),
                rs.getObject("result_revision", Long.class), rs.getObject("changed", Boolean.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private <T> T first(List<T> values) {
        return values.isEmpty() ? null : values.getFirst();
    }

    public record Lease(Job job, UUID token) {
    }

    public record Job(UUID id, UUID repositoryId, String type, String state, String phase, int attempts,
                      int maxAttempts, long version, boolean retryable, String errorCode, Long resultRevision,
                      Boolean changed, Instant createdAt) {
    }

    public static final class LeaseLost extends RuntimeException {
    }

    public static final class QueueFull extends RuntimeException {
    }
}
