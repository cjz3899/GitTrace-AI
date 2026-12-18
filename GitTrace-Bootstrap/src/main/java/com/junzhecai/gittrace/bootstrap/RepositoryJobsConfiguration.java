package com.junzhecai.gittrace.bootstrap;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.junzhecai.gittrace.repository.GitRepositoryStore;
import com.junzhecai.gittrace.repository.GitSnapshotStorage;
import com.junzhecai.gittrace.repository.RepositoryIndex;
import com.junzhecai.gittrace.task.JobQueue;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RepositoryJobsConfiguration {

    @Bean
    RepositoryIndex repositoryIndex(JdbcTemplate jdbc) {
        return new RepositoryIndex(jdbc);
    }

    @Bean
    GitSnapshotStorage gitSnapshotStorage(GitRepositoryStore store) {
        return new GitSnapshotStorage(store);
    }

    @Bean
    JobQueue jobQueue(JdbcTemplate jdbc) {
        return new JobQueue(jdbc);
    }

    @Bean
    ThreadPoolTaskExecutor repositoryExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(2);
        executor.setThreadNamePrefix("gittrace-repository-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        return executor;
    }

    @Bean
    RepositoryJobRunner repositoryJobRunner(JobQueue jobs, RepositoryIndex index, GitSnapshotStorage storage,
                                            PlatformTransactionManager manager,
                                            ThreadPoolTaskExecutor repositoryExecutor) {
        return new RepositoryJobRunner(jobs, index, storage, new TransactionTemplate(manager), repositoryExecutor);
    }
}
