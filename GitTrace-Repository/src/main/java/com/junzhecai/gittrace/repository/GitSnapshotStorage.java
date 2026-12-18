package com.junzhecai.gittrace.repository;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.ObjectWalk;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.URIish;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

public final class GitSnapshotStorage {

    static final String INCOMING = "refs/gittrace/incoming/";
    private static final String REMOTE_HEAD = INCOMING + "HEAD";
    private static final String HISTORY = "refs/gittrace/history/";
    private static final int BATCH_SIZE = 256;
    private static final int MAX_COMMITS = 100_000;
    private static final int MAX_REFS = 10_000;
    private static final int MAX_HISTORY_OBJECTS = 1_000_000;

    private final GitRepositoryStore store;

    public GitSnapshotStorage(GitRepositoryStore store) {
        this.store = store;
    }

    public Source source(String type, String rootId, String relativePath, String address) {
        if ("GITHUB".equals(type) && address != null && rootId == null && relativePath == null) {
            String url = GitRepositoryStore.githubUrl(address);
            String display = url.substring(url.lastIndexOf('/') + 1, url.length() - 4);
            store.requireSourceEnabled(type);
            return new Source(type, url.toLowerCase(Locale.ROOT), url, display);
        }
        if ("LOCAL".equals(type) && "default".equals(rootId) && address == null
                && relativePath != null && !relativePath.isBlank() && relativePath.length() <= 1024) {
            Path relative = Path.of(relativePath);
            if (relative.isAbsolute() || relativePath.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("本地导入只接受相对路径");
            }
            for (Path segment : relative) {
                if ("..".equals(segment.toString())) {
                    throw new IllegalArgumentException("本地导入路径包含父目录");
                }
            }
            Path normalized = relative.normalize();
            String value = normalized.toString().isEmpty() ? "." : normalized.toString();
            String display = ".".equals(value) ? "本地仓库" : normalized.getFileName().toString();
            store.requireSourceEnabled(type);
            return new Source(type, value, value, display);
        }
        throw new IllegalArgumentException("Git 仓库来源参数无效");
    }

    public void validateTrackedRef(String trackedRef) {
        GitRepositoryStore.validateTrackedRef(trackedRef);
    }

    public void withRepositoryLock(UUID repositoryId, LockedOperation operation) throws IOException {
        Path lockRoot = store.storageRoot().resolve(".locks");
        Files.createDirectories(lockRoot);
        Path lockFile = lockRoot.resolve(repositoryId + ".lock");
        try (var channel = FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS)) {
            try (var lock = channel.tryLock()) {
                if (lock == null) {
                    throw new IOException("仓库正在由另一个工作线程处理");
                }
                operation.run();
            } catch (OverlappingFileLockException e) {
                throw new IOException("仓库正在由另一个工作线程处理", e);
            }
        }
    }

    public Candidate fetch(UUID repositoryId, String type, String value, String trackedRef, String previousTip)
            throws IOException {
        store.requireSourceEnabled(type);
        initialize(repositoryId);
        try (Repository repository = store.open(repositoryId)) {
            String defaultRef = "LOCAL".equals(type) ? fetchLocal(repository, value)
                    : fetchGithub(repository, value);
            String selectedRef = trackedRef == null ? defaultRef : trackedRef;
            Ref ref = selectedRef == null ? null : repository.exactRef(INCOMING + selectedRef);
            if (ref == null || ref.getObjectId() == null) {
                throw new TrackedRefMissing();
            }
            List<Ref> refs = repository.getRefDatabase().getRefsByPrefix(INCOMING + "refs/");
            if (refs.size() > MAX_REFS) {
                throw new IOException("分支及 Tag 数量超过上限");
            }
            GitRepositoryStore.enforceStorageLimit(store.storageRoot().resolve(repositoryId.toString()));
            var entries = new ArrayList<SnapshotRef>();
            String tip = ref.getObjectId().name();
            boolean fastForward;
            try (var walk = new RevWalk(repository)) {
                walk.setRetainBody(false);
                var target = walk.parseCommit(ref.getObjectId());
                fastForward = previousTip != null && (tip.equals(previousTip)
                        || walk.isMergedInto(walk.parseCommit(ObjectId.fromString(previousTip)), target));
                for (Ref item : refs) {
                    String name = item.getName().substring(INCOMING.length());
                    boolean branch = name.startsWith(Constants.R_HEADS);
                    var object = branch ? walk.parseCommit(item.getObjectId())
                            : walk.peel(walk.parseAny(item.getObjectId()));
                    entries.add(new SnapshotRef(name, branch ? "BRANCH" : "TAG", item.getObjectId().name(),
                            object instanceof RevCommit ? object.name() : null));
                }
            }
            pin(repository, tip);
            entries.sort(Comparator.comparing(SnapshotRef::name));
            return new Candidate(selectedRef, tip, fastForward, List.copyOf(entries));
        }
    }

    public void pruneUnpublishedPins(UUID repositoryId, Set<String> publishedTips) throws IOException {
        if (!Files.isDirectory(store.storageRoot().resolve(repositoryId.toString()), NOFOLLOW_LINKS)) {
            return;
        }
        try (Repository repository = store.open(repositoryId)) {
            for (Ref pin : repository.getRefDatabase().getRefsByPrefix(HISTORY)) {
                if (publishedTips.contains(pin.getName().substring(HISTORY.length()))) {
                    continue;
                }
                var update = repository.updateRef(pin.getName());
                update.setForceUpdate(true);
                var result = update.delete();
                if (result != RefUpdate.Result.FORCED && result != RefUpdate.Result.NO_CHANGE) {
                    throw new IOException("无法清理未发布的 Git 快照引用");
                }
            }
        }
    }

    public void walkHistory(UUID repositoryId, String tip, String exclude, Consumer<List<IndexedCommit>> consumer)
            throws IOException {
        try (Repository repository = store.open(repositoryId); var walk = new ObjectWalk(repository)) {
            walk.setRetainBody(false);
            walk.markStart(walk.parseAny(ObjectId.fromString(tip)));
            if (exclude != null) {
                walk.markUninteresting(walk.parseAny(ObjectId.fromString(exclude)));
            }
            var batch = new ArrayList<IndexedCommit>(BATCH_SIZE);
            int count = 0;
            for (RevCommit commit; (commit = walk.next()) != null; ) {
                if (++count > MAX_COMMITS) {
                    throw new HistoryLimit();
                }
                walk.parseBody(commit);
                batch.add(new IndexedCommit(GitRepositoryReader.describe(commit), commit.getTree().name(),
                        commit.getAuthorIdent().getWhenAsInstant()));
                commit.disposeBody();
                if (batch.size() == BATCH_SIZE) {
                    consumer.accept(List.copyOf(batch));
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                consumer.accept(List.copyOf(batch));
            }
            int objects = 0;
            for (var object = walk.nextObject(); object != null; object = walk.nextObject()) {
                if (++objects > MAX_HISTORY_OBJECTS) {
                    throw new HistoryLimit();
                }
                if (!walk.getObjectReader().has(object, object.getType())) {
                    throw new IOException("Git 历史快照缺少对象");
                }
            }
        }
    }

    private void initialize(UUID repositoryId) throws IOException {
        Path root = store.storageRoot();
        Path target = root.resolve(repositoryId.toString());
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            return;
        }
        Path stage = Files.createTempDirectory(root, ".managed-");
        try {
            initializeBare(stage);
            Files.move(stage, target, ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            GitRepositoryStore.discard(stage, e);
            throw e;
        }
    }

    private static void initializeBare(Path stage) throws IOException {
        try (Git git = Git.init().setBare(true).setDirectory(stage.toFile()).call()) {
            if (!git.getRepository().isBare()) {
                throw new IOException("托管目录必须是裸仓库");
            }
        } catch (GitAPIException e) {
            throw new IOException("无法初始化托管 Git 仓库", e);
        }
    }

    private String fetchLocal(Repository repository, String value) throws IOException {
        Path source = store.localGitDirectory(value);
        GitRepositoryStore.validateLocalFormat(source);
        String head = GitRepositoryStore.readControlFile(source.resolve(Constants.HEAD)).strip();
        String defaultRef = head.startsWith("ref: ") ? head.substring(5) : null;
        Path stage = Files.createTempDirectory(store.storageRoot(), ".local-fetch-");
        try {
            initializeBare(stage);
            GitRepositoryStore.copyLocalData(source, stage);
            try (Repository sanitized = GitRepositoryStore.openBare(stage)) {
                var advertised = GitRepositoryStore.visibleRefs(sanitized);
                if (advertised.size() > MAX_REFS) {
                    throw new IOException("分支及 Tag 数量超过上限");
                }
            }
            fetchRefs(repository, stage.toUri().toString(), false);
        } catch (IOException | RuntimeException e) {
            GitRepositoryStore.discard(stage, e);
            throw e;
        }
        var cleanup = new IOException("无法清理临时 Git 仓库");
        GitRepositoryStore.discard(stage, cleanup);
        if (cleanup.getSuppressed().length != 0) {
            throw cleanup;
        }
        return defaultRef;
    }

    private static String fetchGithub(Repository repository, String value) throws IOException {
        String url = GitRepositoryStore.githubUrl(value);
        var config = repository.getConfig();
        config.setBoolean("http", url, "followRedirects", false);
        config.setBoolean("http", url, "sslVerify", true);
        config.setString("http", url, "extraHeader", "");
        Ref head = fetchRefs(repository, url, true);
        if (head == null) {
            return null;
        }
        if (head.isSymbolic()) {
            return head.getLeaf().getName();
        }
        return repository.getRefDatabase().getRefsByPrefix(INCOMING + Constants.R_HEADS).stream()
                .filter(ref -> Objects.equals(ref.getObjectId(), head.getObjectId()))
                .map(ref -> ref.getName().substring(INCOMING.length()))
                .sorted().findFirst().orElse(null);
    }

    private static Ref fetchRefs(Repository repository, String url, boolean remote) throws IOException {
        var specs = new ArrayList<RefSpec>();
        for (String prefix : List.of(Constants.R_HEADS, Constants.R_TAGS)) {
            specs.add(new RefSpec("+" + prefix + "*:" + INCOMING + prefix + "*"));
        }
        if (remote) {
            specs.add(new RefSpec("+HEAD:" + REMOTE_HEAD));
        }
        try (Transport transport = Transport.open(repository, new URIish(url))) {
            transport.setOptionUploadPack("git-upload-pack");
            transport.setCredentialsProvider(null);
            transport.setTimeout(20);
            transport.setCheckFetchedObjects(true);
            transport.setRemoveDeletedRefs(true);
            transport.setTagOpt(TagOpt.NO_TAGS);
            var result = transport.fetch(NullProgressMonitor.INSTANCE, specs);
            for (var update : result.getTrackingRefUpdates()) {
                switch (update.getResult()) {
                    case NEW, NO_CHANGE, FORCED, FAST_FORWARD -> { }
                    default -> throw new IOException("Git 引用更新失败");
                }
            }
            return result.getAdvertisedRef(Constants.HEAD);
        } catch (URISyntaxException e) {
            throw new IOException("Git 来源地址无法识别", e);
        }
    }

    private static void pin(Repository repository, String tip) throws IOException {
        ObjectId oid = ObjectId.fromString(tip);
        var update = repository.updateRef(HISTORY + tip);
        update.setNewObjectId(oid);
        var result = update.update();
        if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.NO_CHANGE) {
            throw new IOException("无法固定 Git 快照的提交对象");
        }
    }

    @FunctionalInterface
    public interface LockedOperation {
        void run() throws IOException;
    }

    public record Source(String type, String key, String value, String displayName) {
    }

    public record Candidate(String trackedRef, String tip, boolean fastForward, List<SnapshotRef> refs) {
    }

    public record SnapshotRef(String name, String kind, String targetSha, String commitSha) {
    }

    public record IndexedCommit(GitRepositoryReader.Commit commit, String treeSha, Instant authoredAt) {
    }

    public static final class TrackedRefMissing extends IOException {
        public TrackedRefMissing() {
            super("跟踪分支不存在或没有提交");
        }
    }

    public static final class HistoryLimit extends IOException {
        public HistoryLimit() {
            super("提交数量超过上限");
        }
    }
}
