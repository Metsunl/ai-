package com.team.briefing.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class AsyncConfig {

    public static final String GENERATION_EXECUTOR = "generationExecutor";

    /**
     * Single-threaded executor for generation jobs. Combined with the database-level
     * single-active-job index this guarantees that only one job can run at a time.
     */
    @Bean(name = GENERATION_EXECUTOR)
    public ThreadPoolTaskExecutor generationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("briefing-gen-");
        executor.setDaemon(true);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(8);
        executor.initialize();
        return executor;
    }
}
