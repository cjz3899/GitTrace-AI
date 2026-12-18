package com.junzhecai.gittrace.api;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.junzhecai.gittrace.repository.GitRepositoryReader;
import com.junzhecai.gittrace.repository.GitRepositoryReader.Commit;
import com.junzhecai.gittrace.repository.RepositoryIndex;
import com.junzhecai.gittrace.repository.RepositoryIndex.RegisteredRepository;
import com.junzhecai.gittrace.repository.RepositoryIndex.Snapshot;
import com.junzhecai.gittrace.task.JobQueue;

@RestController
@RequestMapping("/api/v1")
class RepositoryController {

    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{40}");
    private static final Pattern SECRET = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----|\\b(?:gh[pousr]_|github_pat_)[A-Za-z0-9_]{20,}|\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b");

    private final RepositoryIndex index;
    private final RepositoryCommands commands;
    private final GitRepositoryReader reader;
    private final JobQueue jobs;
    private final PageCursor cursors;
    private final ApiSession session;

    RepositoryController(RepositoryIndex index, RepositoryCommands commands, GitRepositoryReader reader,
                         JobQueue jobs, PageCursor cursors, ApiSession session) {
        this.index = index;
        this.commands = commands;
        this.reader = reader;
        this.jobs = jobs;
        this.cursors = cursors;
        this.session = session;
    }

    @PostMapping(path = "/session", consumes = MediaType.APPLICATION_JSON_VALUE)
    Object login(HttpServletRequest request, @RequestBody Login body) {
        return ApiResponse.ok(request, Map.of("csrfToken", session.login(request, body.token())));
    }

    @DeleteMapping("/session")
    Object logout(HttpServletRequest request) {
        request.getSession(false).invalidate();
        return ApiResponse.ok(request, Map.of("signedOut", true));
    }

    @PostMapping(path = "/repositories", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> importRepository(HttpServletRequest request, @RequestBody RepositoryCommands.ImportRequest body,
                                       @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accepted(request, commands.register(body, key));
    }

    @PostMapping("/repositories/{repositoryId}/sync")
    ResponseEntity<?> sync(HttpServletRequest request, @PathVariable UUID repositoryId,
                           @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accepted(request, commands.sync(repositoryId, key));
    }

    @PostMapping("/jobs/{jobId}/retry")
    ResponseEntity<?> retry(HttpServletRequest request, @PathVariable UUID jobId,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accepted(request, commands.retry(jobId, key));
    }

    @GetMapping("/jobs/{jobId}")
    Object job(HttpServletRequest request, @PathVariable UUID jobId) {
        var job = jobs.get(jobId);
        if (job == null) {
            throw ApiFailure.missing();
        }
        return ApiResponse.ok(request, jobView(job));
    }

    @GetMapping("/repositories")
    Object repositories(HttpServletRequest request, @RequestParam(defaultValue = "50") int limit,
                        @RequestParam(required = false) String cursor) {
        checkLimit(limit);
        String[] decoded = cursors.decode("repositories", cursor, 1);
        var rows = index.list(decoded == null ? null : UUID.fromString(decoded[0]), limit + 1);
        var visible = page(rows, limit);
        String next = rows.size() > limit ? cursors.encode("repositories", visible.getLast().id().toString()) : null;
        return ApiResponse.ok(request, new Page<>(visible.stream().map(this::view).toList(), next));
    }

    @GetMapping("/repositories/{repositoryId}")
    Object repository(HttpServletRequest request, @PathVariable UUID repositoryId) {
        var repository = view(requireRepository(repositoryId));
        return ApiResponse.ok(request, new RepositoryDetails(repository, jobView(jobs.latest(repositoryId))));
    }

    @GetMapping("/repositories/{repositoryId}/refs")
    Object refs(HttpServletRequest request, @PathVariable UUID repositoryId, @RequestParam String kind,
                @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String cursor) {
        checkLimit(limit);
        if (!"BRANCH".equals(kind) && !"TAG".equals(kind)) {
            throw new IllegalArgumentException("引用类型无效");
        }
        String scope = "refs/" + repositoryId + "/" + kind;
        String[] decoded = cursors.decode(scope, cursor, 2);
        var snapshot = snapshot(repositoryId, decoded);
        var rows = index.refs(repositoryId, snapshot.revision(), kind, decoded == null ? "" : decoded[1], limit + 1);
        var visible = page(rows, limit);
        String next = rows.size() > limit
                ? cursors.encode(scope, Long.toString(snapshot.revision()), visible.getLast().name()) : null;
        return ApiResponse.ok(request, new SnapshotPage<>(snapshot.revision(), snapshot.tip(), visible, next));
    }

    @GetMapping("/repositories/{repositoryId}/commits")
    Object commits(HttpServletRequest request, @PathVariable UUID repositoryId,
                   @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String cursor) {
        checkLimit(limit);
        String scope = "commits/" + repositoryId;
        String[] decoded = cursors.decode(scope, cursor, 3);
        var snapshot = snapshot(repositoryId, decoded);
        var rows = index.commits(repositoryId, snapshot, decoded == null ? null : Instant.parse(decoded[1]),
                decoded == null ? null : decoded[2], limit + 1);
        var visible = page(rows, limit);
        String next = null;
        if (rows.size() > limit) {
            Commit last = visible.getLast();
            next = cursors.encode(scope, Long.toString(snapshot.revision()), last.committedAt().toString(), last.sha());
        }
        var timeline = visible.stream().map(commit -> new TimelineCommit(commit.sha(), commit.parentShas(),
                clean(commit.authorName()), commit.committedAt(), clean(commit.subject()), "NOT_ANALYZED")).toList();
        return ApiResponse.ok(request, new SnapshotPage<>(snapshot.revision(), snapshot.tip(), timeline, next));
    }

    @GetMapping("/repositories/{repositoryId}/commits/{sha}")
    Object commit(HttpServletRequest request, @PathVariable UUID repositoryId, @PathVariable String sha) {
        Commit commit = requireCommit(repositoryId, sha);
        String base = commit.parentShas().isEmpty() ? null : commit.parentShas().getFirst();
        return ApiResponse.ok(request, new CommitDetails(commit.sha(), commit.parentShas(), base,
                clean(commit.authorName()), commit.committedAt(), clean(commit.subject()), clean(commit.message()),
                commit.messageTruncated()));
    }

    @GetMapping("/repositories/{repositoryId}/commits/{sha}/diff")
    Object diff(HttpServletRequest request, @PathVariable UUID repositoryId, @PathVariable String sha,
                @RequestParam(required = false) String baseSha, @RequestParam(required = false) Integer fileId,
                @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String cursor)
            throws IOException {
        checkLimit(limit);
        Commit commit = requireCommit(repositoryId, sha);
        String base = resolveBase(commit, baseSha);
        if (fileId != null) {
            if (cursor != null) {
                throw new IllegalArgumentException("单文件读取不接受分页游标");
            }
            var patch = reader.fileDiff(repositoryId, commit.sha(), base, fileId, commit.sha());
            if (sensitivePath(patch.file().oldPath()) || sensitivePath(patch.file().newPath())
                    || patch.patch() != null && SECRET.matcher(patch.patch()).find()) {
                throw sensitive();
            }
            return ApiResponse.ok(request, new PatchDetails(patch.sha(), patch.baseSha(), changedFile(patch.file()),
                    patch.contentStatus(), patch.patch(), patch.edits()));
        }
        String scope = "diff/" + repositoryId + "/" + commit.sha() + "/" + base;
        String[] decoded = cursors.decode(scope, cursor, 1);
        var diff = reader.diff(repositoryId, commit.sha(), base,
                decoded == null ? 0 : Integer.parseInt(decoded[0]), limit, commit.sha());
        String next = diff.files().nextOffset() == null ? null
                : cursors.encode(scope, diff.files().nextOffset().toString());
        return ApiResponse.ok(request, new ChangePage(diff.sha(), diff.baseSha(), diff.renameDetectionComplete(),
                diff.totalFiles(), diff.files().items().stream().map(RepositoryController::changedFile).toList(), next));
    }

    @GetMapping("/repositories/{repositoryId}/source")
    Object source(HttpServletRequest request, @PathVariable UUID repositoryId, @RequestParam String sha,
                  @RequestParam String path, @RequestParam int startLine, @RequestParam int endLine) throws IOException {
        Commit commit = requireCommit(repositoryId, sha);
        if (sensitivePath(path)) {
            throw sensitive();
        }
        var source = reader.source(repositoryId, commit.sha(), path, startLine, endLine, commit.sha());
        if (source.lines().stream().anyMatch(line -> SECRET.matcher(line).find())) {
            throw sensitive();
        }
        Integer lastLine = source.lines().isEmpty() ? null : source.startLine() + source.lines().size() - 1;
        return ApiResponse.ok(request, new SourceDetails(source.sha(), source.blobSha(), source.path(),
                source.lines().isEmpty() ? null : source.startLine(), lastLine, source.totalLines(), source.lines()));
    }

    private Snapshot snapshot(UUID id, String[] cursor) {
        Long revision = cursor == null ? requireRepository(id).currentRevision() : Long.valueOf(cursor[0]);
        if (revision == null) {
            throw ApiFailure.conflict("REPOSITORY_NOT_READY", "仓库尚未发布可读快照");
        }
        Snapshot snapshot = index.snapshot(id, revision);
        if (snapshot == null) {
            throw new ApiFailure(HttpStatus.GONE, "CURSOR_EXPIRED", "仓库快照不可用");
        }
        return snapshot;
    }

    private RegisteredRepository requireRepository(UUID id) {
        RegisteredRepository repository = index.get(id);
        if (repository == null) {
            throw ApiFailure.missing();
        }
        return repository;
    }

    private Commit requireCommit(UUID id, String sha) {
        RegisteredRepository repository = requireRepository(id);
        if (repository.currentRevision() == null) {
            throw ApiFailure.conflict("REPOSITORY_NOT_READY", "仓库尚未发布可读快照");
        }
        Commit commit = index.publishedCommit(id, normalizedSha(sha));
        if (commit == null) {
            throw ApiFailure.missing();
        }
        return commit;
    }

    private RepositoryView view(RegisteredRepository item) {
        Snapshot snapshot = item.currentRevision() == null ? null : index.snapshot(item.id(), item.currentRevision());
        return new RepositoryView(item.id(), item.sourceType(), item.displayName(), item.state(), item.trackedRef(),
                item.currentRevision(), snapshot == null ? null : snapshot.tip(), item.modelAccess(), item.createdAt());
    }

    private ResponseEntity<?> accepted(HttpServletRequest request, RepositoryCommands.Submission submission) {
        var response = ApiResponse.ok(request, submission);
        return submission.jobId() == null ? ResponseEntity.ok(response)
                : ResponseEntity.accepted().location(URI.create("/api/v1/jobs/" + submission.jobId())).body(response);
    }

    private static FileChange changedFile(GitRepositoryReader.ChangedFile file) {
        return new FileChange(file.index(), file.changeType(), file.oldPath(), file.newPath(), file.oldMode(),
                file.newMode(), sensitivePath(file.oldPath()) || sensitivePath(file.newPath())
                ? "SENSITIVE_CONTENT" : null);
    }

    private static JobView jobView(JobQueue.Job job) {
        if (job == null) {
            return null;
        }
        String result = job.resultRevision() == null ? null : "/api/v1/repositories/" + job.repositoryId();
        return new JobView(job.id(), job.repositoryId(), job.type(), job.state(), job.phase(), job.attempts(),
                job.maxAttempts(), job.version(), job.retryable(), job.errorCode(), job.resultRevision(), result,
                job.changed(), job.createdAt());
    }

    private static String resolveBase(Commit commit, String requested) {
        if (requested == null) {
            return commit.parentShas().isEmpty() ? null : commit.parentShas().getFirst();
        }
        String base = normalizedSha(requested);
        if (!commit.parentShas().contains(base)) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "INVALID_COMMIT_BASE", "基线须为目标提交的直接父提交");
        }
        return base;
    }

    private static String normalizedSha(String sha) {
        if (!SHA.matcher(sha).matches()) {
            throw new IllegalArgumentException("需要完整的提交 SHA");
        }
        return sha.toLowerCase(Locale.ROOT);
    }

    private static void checkLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("分页大小超限");
        }
    }

    private static <T> List<T> page(List<T> items, int limit) {
        return items.subList(0, Math.min(items.size(), limit));
    }

    private static boolean sensitivePath(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.toLowerCase(Locale.ROOT);
        String file = normalized.substring(normalized.lastIndexOf('/') + 1);
        return file.equals(".env") || file.startsWith(".env.") || file.equals("credentials")
                || file.equals(".netrc") || file.equals(".npmrc") || file.startsWith("id_rsa")
                || file.startsWith("id_ed25519") || file.endsWith(".pem") || file.endsWith(".key");
    }

    private static ApiFailure sensitive() {
        return new ApiFailure(HttpStatus.FORBIDDEN, "SENSITIVE_CONTENT", "检测到敏感文件或内容");
    }

    private static String clean(String text) {
        return SECRET.matcher(text).replaceAll("[已隐藏]");
    }

    record Login(String token) {
    }

    record Page<T>(List<T> items, String nextCursor) {
    }

    record SnapshotPage<T>(long revision, String tipSha, List<T> items, String nextCursor) {
    }

    record RepositoryView(UUID id, String sourceType, String displayName, String state, String trackedRef,
                          Long revision, String tipSha, boolean modelAccess, Instant createdAt) {
    }

    record RepositoryDetails(RepositoryView repository, JobView latestJob) {
    }

    record TimelineCommit(String sha, List<String> parentShas, String authorName, Instant committedAt,
                          String subject, String analysisStatus) {
    }

    record CommitDetails(String sha, List<String> parentShas, String defaultBaseSha, String authorName,
                         Instant committedAt, String subject, String message, boolean messageTruncated) {
    }

    record ChangePage(String sha, String baseSha, boolean renameDetectionComplete, int totalFiles,
                      List<FileChange> files, String nextCursor) {
    }

    record FileChange(int fileId, String changeType, String oldPath, String newPath, String oldMode,
                      String newMode, String contentStatus) {
    }

    record PatchDetails(String sha, String baseSha, FileChange file, GitRepositoryReader.ContentStatus contentStatus,
                        String patch, List<GitRepositoryReader.EditRange> edits) {
    }

    record SourceDetails(String sha, String blobSha, String path, Integer startLine, Integer endLine,
                         int totalLines, List<String> lines) {
    }

    record JobView(UUID id, UUID repositoryId, String type, String state, String phase, int attempts,
                   int maxAttempts, long version, boolean retryable, String errorCode, Long resultRevision,
                   String resultUrl, Boolean changed, Instant createdAt) {
    }
}
