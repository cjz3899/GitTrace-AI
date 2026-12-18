package com.junzhecai.gittrace.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.junzhecai.gittrace.repository.GitSnapshotStorage;
import com.junzhecai.gittrace.repository.RepositoryIndex;
import com.junzhecai.gittrace.task.JobQueue;

@Service
class RepositoryCommands {

    private final RepositoryIndex index;
    private final GitSnapshotStorage storage;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    RepositoryCommands(RepositoryIndex index, GitSnapshotStorage storage, JobQueue jobs,
                       JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.index = index;
        this.storage = storage;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
    }

    Submission register(ImportRequest body, String key) {
        if (body.source() == null) {
            throw new IllegalArgumentException("缺少仓库来源");
        }
        var request = body.source();
        GitSnapshotStorage.Source source;
        try {
            storage.validateTrackedRef(body.trackedRef());
            source = storage.source(request.type(), request.rootId(), request.path(), request.url());
        } catch (IllegalStateException e) {
            throw new ApiFailure(HttpStatus.FORBIDDEN, "SOURCE_DISABLED", "当前部署未启用该仓库来源");
        } catch (IllegalArgumentException e) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "INVALID_REPOSITORY_SOURCE", "仓库来源或跟踪分支无效");
        }
        String material = source.type() + "\n" + source.key() + "\n" + body.trackedRef() + "\n" + body.modelAccess();
        return write("POST /repositories", key, material, () -> {
            var repository = index.register(source, body.trackedRef(), body.modelAccess());
            if (!Objects.equals(repository.requestedRef(), body.trackedRef())
                    || repository.modelAccess() != body.modelAccess()) {
                throw ApiFailure.conflict("REPOSITORY_PARAMETER_CONFLICT", "同源仓库已使用其他导入参数登记");
            }
            if (repository.currentRevision() != null) {
                return new Submission(repository.id(), null);
            }
            var job = jobs.latest(repository.id());
            if (job == null || "FAILED".equals(job.state())) {
                job = jobs.enqueue(repository.id(), "IMPORT");
                index.importPending(repository.id());
            }
            return new Submission(repository.id(), job.id());
        });
    }

    Submission sync(UUID repositoryId, String key) {
        return write("POST /repositories/" + repositoryId + "/sync", key, "", () -> {
            var repository = index.lock(repositoryId);
            if (repository == null) {
                throw ApiFailure.missing();
            }
            if (repository.currentRevision() == null) {
                throw ApiFailure.conflict("REPOSITORY_NOT_READY", "仓库尚未发布可读快照");
            }
            var job = jobs.enqueue(repositoryId, "SYNC");
            return new Submission(repositoryId, job.id());
        });
    }

    Submission retry(UUID jobId, String key) {
        return write("POST /jobs/" + jobId + "/retry", key, "", () -> {
            var job = jobs.get(jobId);
            if (job == null) {
                throw ApiFailure.missing();
            }
            var repository = index.lock(job.repositoryId());
            if (!"FAILED".equals(job.state()) || !job.retryable()) {
                throw ApiFailure.conflict("JOB_NOT_RETRYABLE", "任务当前不可重试");
            }
            if ("IMPORT".equals(job.type()) && repository.currentRevision() != null) {
                return new Submission(repository.id(), null);
            }
            var replacement = jobs.enqueue(job.repositoryId(), job.type());
            if ("IMPORT".equals(job.type())) {
                index.importPending(repository.id());
            }
            return new Submission(job.repositoryId(), replacement.id());
        });
    }

    private Submission write(String scope, String key, String material, Supplier<Submission> action) {
        if (key != null && (key.isBlank() || key.length() > 128 || key.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("请求幂等键无效");
        }
        return transactions.execute(status -> {
            if (key == null) {
                return action.get();
            }
            String digest = digest(material);
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", scope + "\n" + key);
            jdbc.update("""
                    DELETE FROM gittrace.api_idempotency WHERE route_scope = ? AND request_key = ? AND expires_at <= now()
                    """, scope, key);
            var existing = jdbc.query("""
                    SELECT body_hash, repo_id, job_id FROM gittrace.api_idempotency
                    WHERE route_scope = ? AND request_key = ?
                    """, (rs, row) -> new Replay(rs.getString(1), new Submission(
                    rs.getObject(2, UUID.class), rs.getObject(3, UUID.class))), scope, key);
            if (!existing.isEmpty()) {
                Replay replay = existing.getFirst();
                if (!replay.digest().equals(digest)) {
                    throw ApiFailure.conflict("IDEMPOTENCY_KEY_CONFLICT", "同一幂等键对应了不同的请求参数");
                }
                return replay.submission();
            }
            Submission result = action.get();
            jdbc.update("""
                    INSERT INTO gittrace.api_idempotency(route_scope, request_key, body_hash, repo_id, job_id, expires_at)
                    VALUES (?, ?, ?, ?, ?, now() + interval '1 day')
                    """, scope, key, digest, result.repositoryId(), result.jobId());
            return result;
        });
    }

    @Scheduled(fixedDelay = 3_600_000)
    void cleanupKeys() {
        jdbc.update("DELETE FROM gittrace.api_idempotency WHERE expires_at <= now()");
    }

    private static String digest(String material) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record ImportRequest(SourceRequest source, String trackedRef, boolean modelAccess) {
    }

    record SourceRequest(String type, String rootId, String path, String url) {
    }

    record Submission(UUID repositoryId, UUID jobId) {
    }

    private record Replay(String digest, Submission submission) {
    }
}
