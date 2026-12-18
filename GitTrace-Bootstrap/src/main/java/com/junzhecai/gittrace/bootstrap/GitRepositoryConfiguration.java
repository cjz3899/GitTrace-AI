package com.junzhecai.gittrace.bootstrap;

import java.nio.file.Path;

import com.junzhecai.gittrace.repository.GitRepositoryReader;
import com.junzhecai.gittrace.repository.GitRepositoryStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class GitRepositoryConfiguration {

    @Bean
    GitRepositoryStore gitRepositoryStore(@Value("${gittrace.git.storage-directory}") String storage,
                                          @Value("${gittrace.git.import-directory}") String imports,
                                          @Value("${gittrace.git.github-enabled}") boolean githubEnabled) {
        Path importRoot = imports.isBlank() ? null : Path.of(imports);
        return new GitRepositoryStore(Path.of(storage), importRoot, githubEnabled);
    }

    @Bean
    GitRepositoryReader gitRepositoryReader(GitRepositoryStore store) {
        return new GitRepositoryReader(store);
    }
}
