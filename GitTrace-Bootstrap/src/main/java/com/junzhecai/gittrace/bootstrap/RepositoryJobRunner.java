package com.junzhecai.gittrace.bootstrap;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import com.junzhecai.gittrace.repository.GitSnapshotStorage;
import com.junzhecai.gittrace.repository.RepositoryIndex;
import com.junzhecai.gittrace.repository.RepositoryIndex.Snapshot;
import com.junzhecai.gittrace.task.JobQueue;
import com.junzhecai.gittrace.task.JobQueue.Lease;
import com.junzhecai.gittrace.task.JobQueue.LeaseLost;

final class RepositoryJobRunner {

    private static final Logger log = LoggerFactory.getLogger(RepositoryJobRunner.class);
    private static final int WORKERS = 2;
    private static final int MAX_GENERATION_COMMITS = 100_000;
    private static final int MAX_RETAINED_ENTRIES = 500_000;
    private static final long MAX_REVISIONS = 1_000;
    private static final long MAX_RUNNING_NANOS = Duration.ofMinutes(15).toNanos();

    private final JobQueue jobs;
    private final RepositoryIndex index;
    private final GitSnapshotStorage storage;
    private final TransactionTemplate transactions;
    private final TaskExecutor executor;
    private final ConcurrentHashMap<Lease, Long> active = new ConcurrentHashMap<>();

    RepositoryJobRunner(JobQueue jobs, RepositoryIndex index, GitSnapshotStorage storage,
                        TransactionTemplate transactions, TaskExecutor executor) {
        this.jobs = jobs;
        this.index = index;
        this.storage = storage;
        this.transactions = transactions;
        this.executor = executor;
    }

    @Scheduled(fixedDelayString = "${gittrace.jobs.poll-delay-ms:1000}")
    void poll() {
        long now = System.nanoTime();
        active.forEach((lease, startedAt) -> {
            if (now - startedAt < MAX_RUNNING_NANOS) {
                jobs.renew(lease);
            }
        });
        transactions.executeWithoutResult(status -> {
            for (var job : jobs.expireExhausted()) {
                index.removeStaging(job.repositoryId(), job.id());
                if ("IMPORT".equals(job.type())) {
                    index.failImport(job.repositoryId());
                }
            }
        });
        while (active.size() < WORKERS) {
            Lease lease = jobs.claim();
            if (lease == null) {
                return;
            }
            active.put(lease, System.nanoTime());
            try {
                executor.execute(() -> run(lease));
            } catch (RejectedExecutionException e) {
                active.remove(lease);
                throw e;
            }
        }
    }

    private void run(Lease lease) {
        UUID id = lease.job().repositoryId();
        try {
            storage.withRepositoryLock(id, () -> synchronize(lease, id));
        } catch (LeaseLost e) {
            log.info("任务 {} 的租约已失效", lease.job().id());
        } catch (GitSnapshotStorage.TrackedRefMissing e) {
            fail(lease, "TRACKED_REF_MISSING", false);
        } catch (GitSnapshotStorage.HistoryLimit | SnapshotLimit e) {
            fail(lease, "REPOSITORY_LIMIT_EXCEEDED", false);
        } catch (IllegalArgumentException e) {
            fail(lease, "INVALID_REPOSITORY_SOURCE", false);
        } catch (IOException e) {
            fail(lease, "GIT_SYNC_FAILED", true);
        } catch (RuntimeException e) {
            log.warn("处理仓库任务 {} 失败，异常类型为 {}", lease.job().id(), e.getClass().getSimpleName());
            fail(lease, "JOB_FAILED", true);
        } finally {
            active.remove(lease);
        }
    }

    private void synchronize(Lease lease, UUID id) throws IOException {
        var repository = transactions.execute(status -> {
            jobs.fence(lease);
            index.removeStaging(id, null);
            return index.get(id);
        });
        Objects.requireNonNull(repository);
        Snapshot previous = repository.currentRevision() == null ? null : index.snapshot(id, repository.currentRevision());
        storage.pruneUnpublishedPins(id, Set.copyOf(index.publishedTips(id)));
        String trackedRef = previous == null ? repository.requestedRef() : repository.trackedRef();
        var candidate = storage.fetch(id, repository.sourceType(), repository.sourceValue(),
                trackedRef, previous == null ? null : previous.tip());

        boolean sameTip = previous != null && previous.tip().equals(candidate.tip());
        if (sameTip && Set.copyOf(index.allRefs(id, previous.revision())).equals(Set.copyOf(candidate.refs()))) {
            transactions.executeWithoutResult(status -> jobs.succeed(lease, previous.revision(), false));
            return;
        }
        long revision = previous == null ? 1 : previous.revision() + 1;
        long generation = previous != null && candidate.fastForward() ? previous.generation() : revision;
        if (revision > MAX_REVISIONS) {
            throw new SnapshotLimit();
        }
        var snapshot = new Snapshot(revision, generation, candidate.tip());
        transactions.executeWithoutResult(status -> {
            jobs.fence(lease);
            index.stage(id, lease.job().id(), snapshot, candidate.refs());
            jobs.phase(lease, "INDEXING");
        });
        if (!sameTip) {
            long generationCount = index.countHistory(id, generation);
            long retainedCount = index.countHistory(id, null);
            String exclude = previous != null && candidate.fastForward() ? previous.tip() : null;
            var budget = new HistoryBudget(generationCount, retainedCount);
            storage.walkHistory(id, candidate.tip(), exclude, batch -> {
                budget.add(batch.size());
                transactions.executeWithoutResult(status -> {
                    jobs.fence(lease);
                    index.append(id, snapshot, batch);
                });
            });
        }
        transactions.executeWithoutResult(status -> {
            jobs.fence(lease);
            index.publish(id, lease.job().id(), snapshot, candidate.trackedRef());
            jobs.succeed(lease, revision, true);
        });
    }

    private void fail(Lease lease, String code, boolean retryable) {
        try {
            transactions.executeWithoutResult(status -> {
                boolean terminal = jobs.fail(lease, code, retryable);
                index.removeStaging(lease.job().repositoryId(), lease.job().id());
                if (terminal && "IMPORT".equals(lease.job().type())) {
                    index.failImport(lease.job().repositoryId());
                }
            });
        } catch (LeaseLost e) {
            log.info("任务 {} 的租约已失效", lease.job().id());
        }
    }

    private static final class HistoryBudget {
        private long generation;
        private long retained;

        HistoryBudget(long generation, long retained) {
            this.generation = generation;
            this.retained = retained;
        }

        void add(int count) {
            generation += count;
            retained += count;
            if (generation > MAX_GENERATION_COMMITS || retained > MAX_RETAINED_ENTRIES) {
                throw new SnapshotLimit();
            }
        }
    }

    private static final class SnapshotLimit extends RuntimeException {
    }
}
