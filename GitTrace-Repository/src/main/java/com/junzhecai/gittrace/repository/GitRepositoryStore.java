package com.junzhecai.gittrace.repository;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.ConfigInvalidException;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.ObjectWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.URIish;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

public final class GitRepositoryStore {

    private static final long MAX_STORAGE_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_COMMITS = 100_000;
    private static final int MAX_OBJECTS = 1_000_000;
    private static final int MAX_REFS = 10_000;
    private static final int MAX_LOCAL_FILES = 200_000;
    private static final int MAX_CONTROL_BYTES = 2 * 1024 * 1024;
    private static final Pattern GITHUB_PATH = Pattern.compile("/[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}");

    private final Path storageRoot;
    private final Path importRoot;
    private final boolean githubEnabled;

    public GitRepositoryStore(Path storageRoot, Path importRoot, boolean githubEnabled) {
        this.storageRoot = storageRoot.toAbsolutePath().normalize();
        this.importRoot = importRoot;
        this.githubEnabled = githubEnabled;
    }

    public ImportedRepository importLocal(String relativePath, String trackedRef) throws IOException {
        validateTrackedRef(trackedRef);
        Path source = localGitDirectory(relativePath);
        validateLocalFormat(source);
        String head = readControlFile(source.resolve(Constants.HEAD)).strip();
        String defaultBranch = head.startsWith("ref: ") ? head.substring(5) : null;
        return importSnapshot(trackedRef, (stage, repository) -> {
            copyLocalData(source, stage);
            return defaultBranch;
        });
    }

    static void copyLocalData(Path source, Path stage) throws IOException {
        var budget = new CopyBudget();
        copyTree(source.resolve("objects"), stage.resolve("objects"), budget);
        copyTree(source.resolve(Constants.R_HEADS), stage.resolve(Constants.R_HEADS), budget);
        copyTree(source.resolve(Constants.R_TAGS), stage.resolve(Constants.R_TAGS), budget);
        copyPackedRefs(source, stage);
    }

    Path storageRoot() {
        return storageRoot;
    }

    void requireSourceEnabled(String type) {
        if ("LOCAL".equals(type) && importRoot == null) {
            throw new IllegalStateException("尚未配置本地 Git 导入目录");
        }
        if ("GITHUB".equals(type) && !githubEnabled) {
            throw new IllegalStateException("公开 GitHub 导入尚未启用");
        }
    }

    public ImportedRepository importGithub(String address, String trackedRef) throws IOException {
        validateTrackedRef(trackedRef);
        String url = githubUrl(address);
        if (!githubEnabled) {
            throw new IllegalStateException("公开 GitHub 导入尚未启用");
        }
        return importSnapshot(trackedRef, (stage, repository) -> {
            var config = repository.getConfig();
            config.setBoolean("http", null, "followRedirects", false);
            config.setBoolean("http", null, "sslVerify", true);
            config.setString("http", null, "extraHeader", "");
            try (Transport transport = Transport.open(repository, new URIish(url))) {
                transport.setCredentialsProvider(null);
                transport.setTimeout(20);
                transport.setCheckFetchedObjects(true);
                transport.setTagOpt(TagOpt.NO_TAGS);
                var result = transport.fetch(NullProgressMonitor.INSTANCE, List.of(
                        new RefSpec(Constants.R_HEADS + "*:" + Constants.R_HEADS + "*"),
                        new RefSpec(Constants.R_TAGS + "*:" + Constants.R_TAGS + "*"),
                        new RefSpec("HEAD:refs/gittrace/origin-head")));
                Ref head = result.getAdvertisedRef(Constants.HEAD);
                if (head == null) {
                    return null;
                }
                if (head.isSymbolic()) {
                    return head.getLeaf().getName();
                }
                return repository.getRefDatabase().getRefsByPrefix(Constants.R_HEADS).stream()
                        .filter(ref -> Objects.equals(ref.getObjectId(), head.getObjectId()))
                        .map(Ref::getName)
                        .sorted()
                        .findFirst()
                        .orElse(null);
            } catch (java.net.URISyntaxException e) {
                throw new IOException("GitHub 地址无法交给 Git 传输层", e);
            }
        });
    }

    Repository open(UUID id) throws IOException {
        Path directory = storageRoot.resolve(id.toString());
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new IOException("找不到已导入的 Git 仓库");
        }
        return openBare(directory);
    }

    static List<Ref> visibleRefs(Repository repository) throws IOException {
        var refs = new ArrayList<>(repository.getRefDatabase().getRefsByPrefix(Constants.R_HEADS));
        refs.addAll(repository.getRefDatabase().getRefsByPrefix(Constants.R_TAGS));
        return refs;
    }

    private ImportedRepository importSnapshot(String requestedRef, SnapshotWriter writer) throws IOException {
        Files.createDirectories(storageRoot);
        UUID id = UUID.randomUUID();
        Path stage = Files.createTempDirectory(storageRoot, ".import-");
        try {
            String defaultRef;
            try (Git git = Git.init().setBare(true).setDirectory(stage.toFile()).call()) {
                defaultRef = writer.write(stage, git.getRepository());
            }
            enforceStorageLimit(stage);
            String selectedRef = requestedRef == null ? defaultRef : requestedRef;
            if (selectedRef == null) {
                throw new IllegalArgumentException("仓库没有可用的默认分支，请指定跟踪分支");
            }
            validateTrackedRef(selectedRef);
            String sha;
            try (Repository repository = openBare(stage)) {
                Ref ref = repository.exactRef(selectedRef);
                if (ref == null || ref.getObjectId() == null) {
                    throw new IllegalArgumentException("跟踪分支不存在或没有提交");
                }
                sha = validateSnapshot(repository, ref);
                RefUpdate.Result result = repository.updateRef(Constants.HEAD, true).link(selectedRef);
                if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FORCED
                        && result != RefUpdate.Result.NO_CHANGE) {
                    throw new IOException("无法保存跟踪分支");
                }
            }
            Files.move(stage, storageRoot.resolve(id.toString()), ATOMIC_MOVE);
            return new ImportedRepository(id, selectedRef, sha);
        } catch (GitAPIException e) {
            var failure = new IOException("无法初始化托管 Git 仓库", e);
            discard(stage, failure);
            throw failure;
        } catch (IOException | RuntimeException e) {
            discard(stage, e);
            throw e;
        }
    }

    Path localGitDirectory(String relativePath) throws IOException {
        if (importRoot == null) {
            throw new IllegalStateException("尚未配置本地 Git 导入目录");
        }
        Path root = importRoot.toRealPath();
        Files.createDirectories(storageRoot);
        Path storage = storageRoot.toRealPath();
        if (storage.startsWith(root) || root.startsWith(storage)) {
            throw new IOException("本地导入目录与托管存储目录必须彼此独立");
        }
        Path relative = Path.of(relativePath);
        if (relative.isAbsolute() || relative.toString().isBlank()) {
            throw new IllegalArgumentException("本地仓库必须使用导入目录内的相对路径");
        }
        Path candidate = root;
        for (Path part : relative) {
            if (part.toString().equals("..")) {
                throw new IllegalArgumentException("本地仓库路径不能向上跳转");
            }
            candidate = candidate.resolve(part);
            if (!Files.isDirectory(candidate, NOFOLLOW_LINKS)) {
                throw new IOException("本地仓库路径不存在、不是目录或包含符号链接");
            }
        }
        Path dotGit = candidate.resolve(".git");
        if (Files.exists(dotGit, NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(dotGit, NOFOLLOW_LINKS)) {
                throw new IOException("本地仓库需要独立的 .git 目录");
            }
            candidate = dotGit;
        }
        if (!Files.isDirectory(candidate.resolve("objects"), NOFOLLOW_LINKS)) {
            throw new IOException("找不到 Git 对象目录");
        }
        Path refs = candidate.resolve("refs");
        if (Files.exists(refs, NOFOLLOW_LINKS) && !Files.isDirectory(refs, NOFOLLOW_LINKS)) {
            throw new IOException("Git 引用目录不能指向其他位置");
        }
        return candidate;
    }

    static void validateLocalFormat(Path source) throws IOException {
        for (String unsupported : List.of("shallow", "commondir", "objects/info/alternates",
                "objects/info/http-alternates")) {
            if (Files.exists(source.resolve(unsupported), NOFOLLOW_LINKS)) {
                throw new IOException("仅支持对象完整且独立的本地 Git 仓库");
            }
        }
        Path sourceConfig = source.resolve("config");
        if (!Files.exists(sourceConfig, NOFOLLOW_LINKS)) {
            return;
        }
        try {
            var config = new Config();
            config.fromText(readControlFile(sourceConfig));
            int version = config.getInt("core", "repositoryformatversion", 0);
            String objectFormat = config.getString("extensions", null, "objectformat");
            String refStorage = config.getString("extensions", null, "refstorage");
            if (version < 0 || version > 1 || (objectFormat != null && !objectFormat.equals("sha1"))
                    || (refStorage != null && !refStorage.equals("files"))
                    || config.getString("extensions", null, "partialclone") != null
                    || config.getSections().stream().anyMatch(section ->
                            section.equalsIgnoreCase("include") || section.equalsIgnoreCase("includeIf"))) {
                throw new IOException("仅支持独立的 SHA-1 Git 对象库和文件式引用");
            }
        } catch (ConfigInvalidException | IllegalArgumentException e) {
            throw new IOException("本地 Git 配置无法识别", e);
        }
    }

    static String githubUrl(String address) {
        URI uri = URI.create(address);
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"github.com".equalsIgnoreCase(uri.getHost())
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || path == null
                || !GITHUB_PATH.matcher(path).matches()) {
            throw new IllegalArgumentException("请使用公开 GitHub 仓库的 HTTPS 地址");
        }
        String repositoryPath = path.endsWith(".git") ? path.substring(0, path.length() - 4) : path;
        String name = repositoryPath.substring(repositoryPath.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("GitHub 仓库名称无效");
        }
        return "https://github.com" + repositoryPath + ".git";
    }

    static void validateTrackedRef(String trackedRef) {
        if (trackedRef != null && (!trackedRef.startsWith(Constants.R_HEADS)
                || !Repository.isValidRefName(trackedRef))) {
            throw new IllegalArgumentException("跟踪分支必须使用 refs/heads/ 开头的完整名字");
        }
    }

    private static String validateSnapshot(Repository repository, Ref tracked) throws IOException {
        return validateSnapshot(repository, tracked, visibleRefs(repository));
    }

    static String validateSnapshot(Repository repository, Ref tracked, List<Ref> refs) throws IOException {
        if (refs.size() > MAX_REFS) {
            throw new IOException("Git 引用数量超过导入上限");
        }
        try (var walk = new ObjectWalk(repository)) {
            walk.setRetainBody(false);
            String sha = walk.parseCommit(tracked.getObjectId()).name();
            for (Ref ref : refs) {
                if (ref.getObjectId() == null) {
                    throw new IOException("Git 引用缺少有效的目标对象");
                }
                var object = (ref.getName().startsWith(Constants.R_HEADS)
                        || ref.getName().startsWith(GitSnapshotStorage.INCOMING + Constants.R_HEADS))
                        ? walk.parseCommit(ref.getObjectId()) : walk.parseAny(ref.getObjectId());
                walk.markStart(object);
            }
            for (int count = 0; walk.next() != null; count++) {
                if (count >= MAX_COMMITS) {
                    throw new IOException("Git 提交数量超过导入上限");
                }
            }
            for (int count = 0; ; count++) {
                var object = walk.nextObject();
                if (object == null) {
                    return sha;
                }
                if (count >= MAX_OBJECTS || !walk.getObjectReader().has(object, object.getType())) {
                    throw new IOException("Git 对象数量超过上限或仓库缺少对象");
                }
            }
        }
    }

    static Repository openBare(Path path) throws IOException {
        return new FileRepositoryBuilder().setGitDir(path.toFile()).setBare().setMustExist(true).build();
    }

    static String readControlFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw new IOException("Git 元数据文件类型无效");
        }
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_CONTROL_BYTES + 1);
            if (bytes.length > MAX_CONTROL_BYTES) {
                throw new IOException("Git 元数据文件大小超过导入上限");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static void copyTree(Path source, Path target, CopyBudget budget) throws IOException {
        if (!Files.exists(source, NOFOLLOW_LINKS)) {
            return;
        }
        boolean objectTree = source.getFileName().toString().equals("objects");
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                Path relative = source.relativize(directory);
                if (relative.getNameCount() > 64) {
                    throw new IOException("Git 仓库目录层级超过导入上限");
                }
                if (objectTree && relative.toString().equals("info")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                budget.countEntry();
                Files.createDirectories(target.resolve(relative));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile() || file.getFileName().toString().endsWith(".promisor")) {
                    throw new IOException("Git 仓库包含特殊文件或部分克隆对象");
                }
                budget.countEntry();
                Path relative = source.relativize(file);
                Path destination = target.resolve(relative);
                if (!objectTree) {
                    String prefix = target.getFileName().toString().equals("heads")
                            ? Constants.R_HEADS : Constants.R_TAGS;
                    String sha = readControlFile(file).strip();
                    if (!Repository.isValidRefName(prefix + relative.toString().replace(java.io.File.separatorChar, '/')) || !ObjectId.isId(sha)) {
                        throw new IOException("本地分支或 Tag 必须直接指向 Git 对象");
                    }
                    budget.consume(sha.length() + 1L);
                    Files.writeString(destination, sha + "\n", CREATE_NEW);
                    return FileVisitResult.CONTINUE;
                }
                try (var input = Files.newInputStream(file, NOFOLLOW_LINKS);
                     var output = Files.newOutputStream(destination, CREATE_NEW)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        budget.consume(count);
                        output.write(buffer, 0, count);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void copyPackedRefs(Path source, Path target) throws IOException {
        Path packed = source.resolve("packed-refs");
        if (!Files.exists(packed, NOFOLLOW_LINKS)) {
            return;
        }
        var output = new StringBuilder();
        boolean selected = false;
        for (String line : readControlFile(packed).lines().toList()) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("^")) {
                if (selected && ObjectId.isId(line.substring(1))) {
                    output.append(line).append('\n');
                } else if (selected) {
                    throw new IOException("本地 packed-refs 的 Tag 目标无效");
                }
                continue;
            }
            String[] entry = line.split(" ", 2);
            if (entry.length != 2 || !ObjectId.isId(entry[0]) || !Repository.isValidRefName(entry[1])) {
                throw new IOException("本地 packed-refs 包含无效引用");
            }
            selected = entry[1].startsWith(Constants.R_HEADS) || entry[1].startsWith(Constants.R_TAGS);
            if (selected) {
                output.append(line).append('\n');
            }
        }
        if (!output.isEmpty()) {
            Files.writeString(target.resolve("packed-refs"), output.toString(), CREATE_NEW);
        }
    }

    static void enforceStorageLimit(Path stage) throws IOException {
        var budget = new CopyBudget();
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                budget.countEntry();
                budget.consume(attributes.size());
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void discard(Path stage, Exception failure) {
        try {
            Files.walkFileTree(stage, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException cleanupError) {
            failure.addSuppressed(cleanupError);
        }
    }

    private static final class CopyBudget {
        private long bytes;
        private int entries;

        void countEntry() throws IOException {
            if (++entries > MAX_LOCAL_FILES) {
                throw new IOException("Git 仓库文件数量超过导入上限");
            }
        }

        void consume(long count) throws IOException {
            bytes += count;
            if (bytes > MAX_STORAGE_BYTES) {
                throw new IOException("Git 仓库存储体积超过导入上限");
            }
        }
    }

    @FunctionalInterface
    private interface SnapshotWriter {
        String write(Path stage, Repository repository) throws IOException;
    }

    public record ImportedRepository(UUID id, String trackedRef, String tipSha) {
    }
}
