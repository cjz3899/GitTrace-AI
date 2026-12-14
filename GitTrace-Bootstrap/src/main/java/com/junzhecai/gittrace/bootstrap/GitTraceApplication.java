package com.junzhecai.gittrace.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.junzhecai.gittrace")
public class GitTraceApplication {

    public static void main(String[] args) {
        SpringApplication.run(GitTraceApplication.class, args);
    }
}
