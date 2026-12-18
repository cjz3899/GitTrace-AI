package com.junzhecai.gittrace.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

import com.junzhecai.gittrace.repository.GitSnapshotStorage.IndexedCommit;
import com.junzhecai.gittrace.repository.GitSnapshotStorage.SnapshotRef;
import com.junzhecai.gittrace.repository.GitSnapshotStorage.Source;

public final class RepositoryIndex {

    private final JdbcTemplate jdbc;

    public RepositoryIndex(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public RegisteredRepository register(Source source, String trackedRef, boolean modelAccess) {
        jdbc.update("""
                INSERT INTO gittrace.git_repository(id, source_type, source_key, source_value, display_name,
                    requested_ref, model_access, state) VALUES (?, ?, ?, ?, ?, ?, ?, 'IMPORTING')
                ON CONFLICT (source_type, source_key) DO NOTHING
                """, UUID.randomUUID(), source.type(), source.key(), source.value(), source.displayName(),
                trackedRef, modelAccess);
        return first(jdbc.query("""
                SELECT * FROM gittrace.git_repository WHERE source_type = ? AND source_key = ? FOR UPDATE
                """, this::mapRepository, source.type(), source.key()));
    }

    public RegisteredRepository get(UUID id) {
        return first(jdbc.query("SELECT * FROM gittrace.git_repository WHERE id = ?", this::mapRepository, id));
    }

    public RegisteredRepository lock(UUID id) {
        return first(jdbc.query("SELECT * FROM gittrace.git_repository WHERE id = ? FOR UPDATE",
                this::mapRepository, id));
    }

    public List<RegisteredRepository> list(UUID after, int limit) {
        return jdbc.query("""
                SELECT * FROM gittrace.git_repository WHERE (CAST(? AS uuid) IS NULL OR id > ?)
                ORDER BY id LIMIT ?
                """, this::mapRepository, after, after, limit);
    }

    public Snapshot snapshot(UUID id, long revision) {
        return first(jdbc.query("""
                SELECT revision, generation, tip_sha FROM gittrace.repository_snapshot
                WHERE repo_id = ? AND revision = ? AND state = 'PUBLISHED'
                """, (rs, row) -> new Snapshot(rs.getLong(1), rs.getLong(2), rs.getString(3)), id, revision));
    }

    public List<String> publishedTips(UUID id) {
        return jdbc.queryForList("""
                SELECT DISTINCT tip_sha FROM gittrace.repository_snapshot
                WHERE repo_id = ? AND state = 'PUBLISHED'
                """, String.class, id);
    }

    public void importPending(UUID id) {
        jdbc.update("UPDATE gittrace.git_repository SET state = 'IMPORTING' WHERE id = ? AND current_revision IS NULL",
                id);
    }

    public void failImport(UUID id) {
        jdbc.update("UPDATE gittrace.git_repository SET state = 'FAILED' WHERE id = ? AND current_revision IS NULL",
                id);
    }

    public void removeStaging(UUID repositoryId, UUID jobId) {
        jdbc.update("""
                DELETE FROM gittrace.repository_snapshot WHERE repo_id = ? AND state = 'STAGING'
                    AND (CAST(? AS uuid) IS NULL OR sync_job_id = ?)
                """, repositoryId, jobId, jobId);
    }

    public void stage(UUID id, UUID jobId, Snapshot snapshot, List<SnapshotRef> refs) {
        jdbc.update("""
                INSERT INTO gittrace.repository_snapshot(repo_id, revision, generation, tip_sha, sync_job_id, state)
                VALUES (?, ?, ?, ?, ?, 'STAGING')
                """, id, snapshot.revision(), snapshot.generation(), snapshot.tip(), jobId);
        jdbc.batchUpdate("""
                INSERT INTO gittrace.git_ref(repo_id, revision, ref_name, kind, target_oid, peeled_commit_sha)
                VALUES (?, ?, ?, ?, ?, ?)
                """, refs, 256, (ps, ref) -> {
                    ps.setObject(1, id);
                    ps.setLong(2, snapshot.revision());
                    ps.setString(3, ref.name());
                    ps.setString(4, ref.kind());
                    ps.setString(5, ref.targetSha());
                    ps.setString(6, ref.commitSha());
                });
    }

    public void append(UUID id, Snapshot snapshot, List<IndexedCommit> commits) {
        jdbc.batchUpdate("""
                INSERT INTO gittrace.git_commit(repo_id, sha, tree_sha, parent_shas, committed_at, authored_at,
                    author_name, subject, message, message_truncated)
                VALUES (?, ?, ?, string_to_array(?, ','), ?, ?, ?, ?, ?, ?)
                ON CONFLICT (repo_id, sha) DO NOTHING
                """, commits, 256, (ps, indexed) -> {
                    var commit = indexed.commit();
                    ps.setObject(1, id);
                    ps.setString(2, commit.sha());
                    ps.setString(3, indexed.treeSha());
                    ps.setString(4, String.join(",", commit.parentShas()));
                    ps.setObject(5, utc(commit.committedAt()));
                    ps.setObject(6, utc(indexed.authoredAt()));
                    ps.setString(7, safeText(commit.authorName()));
                    ps.setString(8, safeText(commit.subject()));
                    ps.setString(9, safeText(commit.message()));
                    ps.setBoolean(10, commit.messageTruncated());
                });
        jdbc.batchUpdate("""
                INSERT INTO gittrace.timeline_entry(repo_id, generation, sha, committed_at, introduced_revision)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (repo_id, generation, sha) DO NOTHING
                """, commits, 256, (ps, indexed) -> {
                    ps.setObject(1, id);
                    ps.setLong(2, snapshot.generation());
                    ps.setString(3, indexed.commit().sha());
                    ps.setObject(4, utc(indexed.commit().committedAt()));
                    ps.setLong(5, snapshot.revision());
                });
    }

    public long countHistory(UUID id, Long generation) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM gittrace.timeline_entry
                WHERE repo_id = ? AND (CAST(? AS bigint) IS NULL OR generation = ?)
                """, Long.class, id, generation, generation);
    }

    public void publish(UUID id, UUID jobId, Snapshot snapshot, String trackedRef) {
        int changed = jdbc.update("""
                UPDATE gittrace.repository_snapshot SET state = 'PUBLISHED', published_at = clock_timestamp()
                WHERE repo_id = ? AND revision = ? AND state = 'STAGING' AND sync_job_id = ?
                """, id, snapshot.revision(), jobId);
        if (changed != 1) {
            throw new IllegalStateException("仓库快照不在待发布状态");
        }
        jdbc.update("""
                UPDATE gittrace.git_repository SET state = 'READY', current_revision = ?, tracked_ref = ? WHERE id = ?
                """, snapshot.revision(), trackedRef, id);
    }

    public List<SnapshotRef> allRefs(UUID id, long revision) {
        return jdbc.query("SELECT * FROM gittrace.git_ref WHERE repo_id = ? AND revision = ?",
                this::mapRef, id, revision);
    }

    public List<SnapshotRef> refs(UUID id, long revision, String kind, String after, int limit) {
        return jdbc.query("""
                SELECT * FROM gittrace.git_ref
                WHERE repo_id = ? AND revision = ? AND kind = ? AND ref_name > ?
                ORDER BY ref_name LIMIT ?
                """, this::mapRef, id, revision, kind, after, limit);
    }

    public List<GitRepositoryReader.Commit> commits(UUID id, Snapshot snapshot, Instant afterTime,
                                                     String afterSha, int limit) {
        OffsetDateTime time = afterTime == null ? null : utc(afterTime);
        return jdbc.query("""
                SELECT metadata.* FROM gittrace.timeline_entry entry
                JOIN gittrace.git_commit metadata ON metadata.repo_id = entry.repo_id AND metadata.sha = entry.sha
                WHERE entry.repo_id = ? AND entry.generation = ? AND entry.introduced_revision <= ?
                    AND (CAST(? AS timestamptz) IS NULL OR (entry.committed_at, entry.sha) < (?, ?))
                ORDER BY entry.committed_at DESC, entry.sha DESC LIMIT ?
                """, this::mapCommit, id, snapshot.generation(), snapshot.revision(), time, time, afterSha, limit);
    }

    public GitRepositoryReader.Commit publishedCommit(UUID id, String sha) {
        return first(jdbc.query("""
                SELECT metadata.* FROM gittrace.git_commit metadata
                WHERE metadata.repo_id = ? AND metadata.sha = ? AND EXISTS (
                    SELECT 1 FROM gittrace.timeline_entry entry
                    JOIN gittrace.repository_snapshot revision ON revision.repo_id = entry.repo_id
                        AND revision.revision = entry.introduced_revision AND revision.state = 'PUBLISHED'
                    WHERE entry.repo_id = metadata.repo_id AND entry.sha = metadata.sha
                )
                """, this::mapCommit, id, sha));
    }

    private RegisteredRepository mapRepository(ResultSet rs, int row) throws SQLException {
        return new RegisteredRepository(rs.getObject("id", UUID.class), rs.getString("source_type"),
                rs.getString("source_value"), rs.getString("display_name"), rs.getString("requested_ref"),
                rs.getString("tracked_ref"), rs.getObject("current_revision", Long.class), rs.getString("state"),
                rs.getBoolean("model_access"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private SnapshotRef mapRef(ResultSet rs, int row) throws SQLException {
        return new SnapshotRef(rs.getString("ref_name"), rs.getString("kind"), rs.getString("target_oid"),
                rs.getString("peeled_commit_sha"));
    }

    private GitRepositoryReader.Commit mapCommit(ResultSet rs, int row) throws SQLException {
        var parents = rs.getArray("parent_shas");
        try {
            return new GitRepositoryReader.Commit(rs.getString("sha"), List.of((String[]) parents.getArray()),
                    rs.getString("author_name"), rs.getObject("committed_at", OffsetDateTime.class).toInstant(),
                    rs.getString("subject"), rs.getString("message"), rs.getBoolean("message_truncated"));
        } finally {
            parents.free();
        }
    }

    private static String safeText(String value) {
        return value.replace('\0', '\uFFFD');
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public record RegisteredRepository(UUID id, String sourceType, String sourceValue, String displayName,
                                       String requestedRef, String trackedRef, Long currentRevision,
                                       String state, boolean modelAccess, Instant createdAt) {
    }

    public record Snapshot(long revision, long generation, String tip) {
    }
}
