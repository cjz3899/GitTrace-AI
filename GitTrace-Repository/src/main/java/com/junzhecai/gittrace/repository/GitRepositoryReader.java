package com.junzhecai.gittrace.repository;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;

public final class GitRepositoryReader {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_OFFSET = 100_000;
    private static final int MAX_SOURCE_LINES = 200;
    private static final int MAX_TEXT_BYTES = 256 * 1024;
    private static final int MAX_PATCH_BYTES = 256 * 1024;
    private static final int MAX_RENAME_ENTRIES = 100;
    private static final int MAX_DIFF_FILES = 10_000;

    private static final Pattern SECRET = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----|\\b(?:gh[pousr]_|github_pat_)[A-Za-z0-9_]{20,}|\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b");

    private final GitRepositoryStore store;

    public GitRepositoryReader(GitRepositoryStore store) {
        this.store = store;
    }

    public Page<GitRef> refs(UUID repositoryId, RefKind kind, int offset, int limit) throws IOException {
        validatePage(offset, limit);
        String prefix = switch (kind) {
            case BRANCH -> Constants.R_HEADS;
            case TAG -> Constants.R_TAGS;
        };
        try (Repository repository = store.open(repositoryId); var walk = new RevWalk(repository)) {
            var refs = repository.getRefDatabase().getRefsByPrefix(prefix).stream()
                    .sorted(Comparator.comparing(org.eclipse.jgit.lib.Ref::getName))
                    .toList();
            var items = new ArrayList<GitRef>();
            for (int index = offset; index < Math.min(refs.size(), offset + limit); index++) {
                var ref = refs.get(index);
                var object = walk.peel(walk.parseAny(ref.getObjectId()));
                items.add(new GitRef(ref.getName(), ref.getObjectId().name(),
                        object instanceof RevCommit ? object.name() : null));
            }
            return new Page<>(List.copyOf(items), nextOffset(offset, limit, refs.size()));
        }
    }

    public CommitPage commits(UUID repositoryId, int offset, int limit) throws IOException {
        validatePage(offset, limit);
        try (Repository repository = store.open(repositoryId); var walk = new RevWalk(repository)) {
            walk.setRetainBody(false);
            walk.sort(RevSort.COMMIT_TIME_DESC);
            RevCommit tip = trackedTip(repository, walk);
            walk.markStart(tip);
            var items = new ArrayList<Commit>();
            int matched = 0;
            RevCommit commit;
            while ((commit = walk.next()) != null && matched < offset + limit) {
                if (matched++ >= offset) {
                    walk.parseBody(commit);
                    items.add(describe(commit));
                }
            }
            return new CommitPage(tip.name(), new Page<>(List.copyOf(items), commit == null ? null : matched));
        }
    }

    public Commit commit(UUID repositoryId, String sha) throws IOException {
        try (Repository repository = store.open(repositoryId); var walk = new RevWalk(repository)) {
            return describe(reachableCommit(repository, walk, sha));
        }
    }

    public DiffPage diff(UUID repositoryId, String sha, String baseSha, int offset, int limit)
            throws IOException {
        return diff(repositoryId, sha, baseSha, offset, limit, null);
    }

    public DiffPage diff(UUID repositoryId, String sha, String baseSha, int offset, int limit,
            String snapshotTip) throws IOException {
        validatePage(offset, limit);
        try (Repository repository = store.open(repositoryId);
             var walk = new RevWalk(repository);
             var reader = repository.newObjectReader();
             var formatter = formatter(reader, OutputStream.nullOutputStream())) {
            RevCommit commit = reachableCommit(repository, walk, sha, snapshotTip);
            RevCommit base = comparisonBase(walk, commit, baseSha);
            Changes changes = scan(formatter, reader, base, commit);
            var files = new ArrayList<ChangedFile>();
            for (int index = offset; index < Math.min(changes.files().size(), offset + limit); index++) {
                files.add(describeFile(index, changes.files().get(index)));
            }
            return new DiffPage(commit.name(), base == null ? null : base.name(), changes.renameDetectionComplete(),
                    changes.files().size(),
                    new Page<>(List.copyOf(files), nextOffset(offset, limit, changes.files().size())));
        }
    }

    public FileDiff fileDiff(UUID repositoryId, String sha, String baseSha, int fileIndex)
            throws IOException {
        return fileDiff(repositoryId, sha, baseSha, fileIndex, null);
    }

    public FileDiff fileDiff(UUID repositoryId, String sha, String baseSha, int fileIndex,
            String snapshotTip) throws IOException {
        if (fileIndex < 0) {
            throw new IllegalArgumentException("变更文件序号不能为负数");
        }
        try (Repository repository = store.open(repositoryId);
             var walk = new RevWalk(repository);
             var reader = repository.newObjectReader();
             var patch = new PatchOutput();
             var formatter = formatter(reader, patch)) {
            RevCommit commit = reachableCommit(repository, walk, sha, snapshotTip);
            RevCommit base = comparisonBase(walk, commit, baseSha);
            Changes changes = scan(formatter, reader, base, commit);
            if (fileIndex >= changes.files().size()) {
                throw new IllegalArgumentException("指定序号没有对应的变更文件");
            }
            DiffEntry entry = changes.files().get(fileIndex);
            ChangedFile file = describeFile(fileIndex, entry);
            String parentSha = base == null ? null : base.name();
            try {
                RawText before = readText(reader, entry.getOldId().toObjectId(), entry.getOldMode(), snapshotTip != null);
                RawText after = readText(reader, entry.getNewId().toObjectId(), entry.getNewMode(), snapshotTip != null);
                var header = formatter.toFileHeader(entry);
                formatter.format(header, before, after);
                var edits = header.toEditList().stream()
                        .map(edit -> new EditRange(edit.getBeginA() + 1, edit.getLengthA(),
                                edit.getBeginB() + 1, edit.getLengthB()))
                        .toList();
                return new FileDiff(commit.name(), parentSha, file, ContentStatus.TEXT, patch.text(), edits);
            } catch (ContentUnavailable e) {
                return new FileDiff(commit.name(), parentSha, file, e.status(), null, List.of());
            }
        }
    }

    public SourceLines source(UUID repositoryId, String sha, String path, int startLine, int endLine)
            throws IOException {
        return source(repositoryId, sha, path, startLine, endLine, null);
    }

    public SourceLines source(UUID repositoryId, String sha, String path, int startLine, int endLine,
            String snapshotTip) throws IOException {
        validateSourcePath(path);
        if (startLine < 1 || endLine < startLine || (long) endLine - startLine >= MAX_SOURCE_LINES) {
            throw new IllegalArgumentException("源码行号从 1 开始，每次最多读取 200 行");
        }
        try (Repository repository = store.open(repositoryId); var walk = new RevWalk(repository);
             var reader = repository.newObjectReader()) {
            RevCommit commit = reachableCommit(repository, walk, sha, snapshotTip);
            try (TreeWalk tree = TreeWalk.forPath(reader, path, commit.getTree())) {
                if (tree == null) {
                    throw new IllegalArgumentException("指定提交中不存在这个路径");
                }
                ObjectId blob = tree.getObjectId(0);
                RawText text = readText(reader, blob, tree.getFileMode(0), snapshotTip != null);
                var lines = new ArrayList<String>();
                for (int index = startLine - 1; index < Math.min(text.size(), endLine); index++) {
                    String line = text.getString(index);
                    lines.add(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
                }
                return new SourceLines(commit.name(), blob.name(), path, startLine, text.size(), List.copyOf(lines));
            }
        }
    }

    private static RevCommit trackedTip(Repository repository, RevWalk walk) throws IOException {
        var head = repository.exactRef(Constants.HEAD);
        if (head == null || !head.isSymbolic() || head.getObjectId() == null) {
            throw new IOException("托管仓库缺少可用的跟踪分支");
        }
        return walk.parseCommit(head.getObjectId());
    }

    private static RevCommit reachableCommit(Repository repository, RevWalk walk, String sha) throws IOException {
        return reachableCommit(repository, walk, sha, null);
    }

    private static RevCommit reachableCommit(Repository repository, RevWalk walk, String sha, String snapshotTip)
            throws IOException {
        ObjectId id = fullSha(sha);
        RevCommit tip = snapshotTip == null ? trackedTip(repository, walk) : walk.parseCommit(fullSha(snapshotTip));
        try {
            RevCommit commit = walk.parseCommit(id);
            if (walk.isMergedInto(commit, tip)) {
                return commit;
            }
        } catch (MissingObjectException | IncorrectObjectTypeException e) {
            throw new IllegalArgumentException("找不到跟踪分支中的指定提交", e);
        }
        throw new IllegalArgumentException("找不到跟踪分支中的指定提交");
    }

    private static RevCommit comparisonBase(RevWalk walk, RevCommit commit, String baseSha) throws IOException {
        if (baseSha == null) {
            return commit.getParentCount() == 0 ? null : walk.parseCommit(commit.getParent(0));
        }
        ObjectId requested = fullSha(baseSha);
        for (RevCommit parent : commit.getParents()) {
            if (parent.equals(requested)) {
                return walk.parseCommit(parent);
            }
        }
        throw new IllegalArgumentException("Diff 基线必须是目标提交的直接父提交");
    }

    private static ObjectId fullSha(String sha) {
        if (sha == null || !ObjectId.isId(sha)) {
            throw new IllegalArgumentException("请传入完整的 40 位 Git Commit SHA");
        }
        return ObjectId.fromString(sha);
    }

    static Commit describe(RevCommit commit) {
        String subject = commit.getShortMessage();
        String message = commit.getFullMessage();
        return new Commit(commit.name(), java.util.Arrays.stream(commit.getParents()).map(RevCommit::name).toList(),
                commit.getAuthorIdent().getName(), commit.getCommitterIdent().getWhenAsInstant(),
                subject.substring(0, Math.min(512, subject.length())),
                message.substring(0, Math.min(8_192, message.length())), message.length() > 8_192);
    }

    private static DiffFormatter formatter(ObjectReader reader, OutputStream output) {
        var formatter = new DiffFormatter(output);
        formatter.setReader(reader, new Config());
        formatter.setBinaryFileThreshold(MAX_TEXT_BYTES);
        formatter.setAbbreviationLength(Constants.OBJECT_ID_STRING_LENGTH);
        return formatter;
    }

    private static Changes scan(DiffFormatter formatter, ObjectReader reader, RevCommit base, RevCommit commit)
            throws IOException {
        formatter.setDetectRenames(false);
        List<DiffEntry> files = formatter.scan(tree(reader, base), tree(reader, commit));
        if (files.size() > MAX_DIFF_FILES) {
            throw new IOException("变更文件数量超过 Diff 读取上限");
        }
        boolean hasAdded = files.stream().anyMatch(entry -> entry.getChangeType() == DiffEntry.ChangeType.ADD);
        boolean hasDeleted = files.stream().anyMatch(entry -> entry.getChangeType() == DiffEntry.ChangeType.DELETE);
        if (!hasAdded || !hasDeleted) {
            return new Changes(files, true);
        }
        if (files.size() > MAX_RENAME_ENTRIES) {
            return new Changes(files, false);
        }
        formatter.setDetectRenames(true);
        var detector = formatter.getRenameDetector();
        detector.setRenameLimit(MAX_RENAME_ENTRIES);
        detector.setBigFileThreshold(MAX_TEXT_BYTES);
        files = formatter.scan(tree(reader, base), tree(reader, commit));
        return new Changes(files, !detector.isOverRenameLimit());
    }

    private static AbstractTreeIterator tree(ObjectReader reader, RevCommit commit) throws IOException {
        return commit == null ? new EmptyTreeIterator() : new CanonicalTreeParser(null, reader, commit.getTree());
    }

    private static ChangedFile describeFile(int index, DiffEntry entry) {
        String before = DiffEntry.DEV_NULL.equals(entry.getOldPath()) ? null : entry.getOldPath();
        String after = DiffEntry.DEV_NULL.equals(entry.getNewPath()) ? null : entry.getNewPath();
        return new ChangedFile(index, entry.getChangeType().name(), before, after,
                entry.getOldMode().toString(), entry.getNewMode().toString());
    }

    private static RawText readText(ObjectReader reader, ObjectId id, FileMode mode, boolean checkSecrets)
            throws IOException {
        if (mode.getBits() == FileMode.MISSING.getBits()) {
            return RawText.EMPTY_TEXT;
        }
        if ((mode.getBits() & FileMode.TYPE_MASK) != FileMode.TYPE_FILE) {
            throw new ContentUnavailable(ContentStatus.UNSUPPORTED_FILE_TYPE);
        }
        var object = reader.open(id, Constants.OBJ_BLOB);
        if (object.getSize() > MAX_TEXT_BYTES) {
            throw new ContentUnavailable(ContentStatus.FILE_TOO_LARGE);
        }
        byte[] bytes = object.getBytes(MAX_TEXT_BYTES);
        if (RawText.isBinary(bytes)) {
            throw new ContentUnavailable(ContentStatus.BINARY);
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (checkSecrets && SECRET.matcher(text).find()) {
                throw new ContentUnavailable(ContentStatus.SENSITIVE_CONTENT);
            }
            if (text.startsWith("version https://git-lfs.github.com/spec/v1\n")
                    || text.startsWith("version https://git-lfs.github.com/spec/v1\r\n")) {
                throw new ContentUnavailable(ContentStatus.LFS_POINTER);
            }
        } catch (CharacterCodingException e) {
            throw new ContentUnavailable(ContentStatus.NON_UTF8);
        }
        return new RawText(bytes);
    }

    private static void validateSourcePath(String path) {
        if (path == null || path.isEmpty() || path.indexOf('\\') >= 0
                || path.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("源码路径必须是 Git 树中的相对路径");
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.equalsIgnoreCase(".git")) {
                throw new IllegalArgumentException("源码路径包含不支持的路径片段");
            }
        }
    }

    private static void validatePage(int offset, int limit) {
        if (offset < 0 || offset > MAX_OFFSET || limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("分页偏移量或页大小超出允许范围");
        }
    }

    private static Integer nextOffset(int offset, int limit, int total) {
        return offset + limit < total ? offset + limit : null;
    }

    private record Changes(List<DiffEntry> files, boolean renameDetectionComplete) {
    }

    private static final class PatchOutput extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        @Override
        public void write(int value) throws IOException {
            checkLength(1);
            buffer.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            checkLength(length);
            buffer.write(bytes, offset, length);
        }

        private void checkLength(int length) throws ContentUnavailable {
            if (length > MAX_PATCH_BYTES - buffer.size()) {
                throw new ContentUnavailable(ContentStatus.PATCH_TOO_LARGE);
            }
        }

        String text() {
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    public record Page<T>(List<T> items, Integer nextOffset) {
    }

    public enum RefKind { BRANCH, TAG }

    public record GitRef(String name, String targetSha, String commitSha) {
    }

    public record Commit(String sha, List<String> parentShas, String authorName, Instant committedAt,
                         String subject, String message, boolean messageTruncated) {
    }

    public record CommitPage(String tipSha, Page<Commit> commits) {
    }

    public record ChangedFile(int index, String changeType, String oldPath, String newPath,
                              String oldMode, String newMode) {
    }

    public record DiffPage(String sha, String baseSha, boolean renameDetectionComplete, int totalFiles,
                           Page<ChangedFile> files) {
    }

    public record EditRange(int oldStartLine, int oldLineCount, int newStartLine, int newLineCount) {
    }

    public record FileDiff(String sha, String baseSha, ChangedFile file, ContentStatus contentStatus,
                           String patch, List<EditRange> edits) {
    }

    public record SourceLines(String sha, String blobSha, String path, int startLine, int totalLines,
                              List<String> lines) {
    }

    public enum ContentStatus {
        TEXT, BINARY, NON_UTF8, UNSUPPORTED_FILE_TYPE, LFS_POINTER, FILE_TOO_LARGE, PATCH_TOO_LARGE, SENSITIVE_CONTENT
    }

    public static final class ContentUnavailable extends IOException {
        private final ContentStatus status;

        private ContentUnavailable(ContentStatus status) {
            super("Git 文本内容无法读取：" + status);
            this.status = status;
        }

        public ContentStatus status() {
            return status;
        }
    }
}
