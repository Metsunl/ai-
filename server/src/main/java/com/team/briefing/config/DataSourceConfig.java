package com.team.briefing.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfig.class);

    @Bean
    public DataSource dataSource(BriefingProperties properties) {
        Path dataDir = properties.resolveDataDir();
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            // Privacy: never log or propagate the local filesystem path.
            log.error("Failed to create application data directory ({})", e.getClass().getSimpleName());
            throw new IllegalStateException("无法创建应用数据目录");
        }
        Path dbFile = dataDir.resolve("data.db");
        String dbPath = dbFile.toAbsolutePath().toString().replace('\\', '/');
        // sqlite-jdbc pragma parameters: boolean values must be true/false (parsed with
        // Boolean.parseBoolean), busy_timeout is milliseconds, transaction_mode=IMMEDIATE
        // makes write transactions take the write lock up front.
        String jdbcUrl = "jdbc:sqlite:" + dbPath
                + "?busy_timeout=15000&foreign_keys=true&transaction_mode=IMMEDIATE";

        HikariConfig config = new HikariConfig();
        config.setPoolName("briefing-sqlite");
        config.setDriverClassName("org.sqlite.JDBC");
        config.setJdbcUrl(jdbcUrl);
        // A single connection serializes SQLite access inside this process; the database
        // unique index on active generation jobs still guards against external writers.
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(30_000);
        config.setAutoCommit(true);
        log.info("SQLite data source initialized");
        return new HikariDataSource(config);
    }
}
