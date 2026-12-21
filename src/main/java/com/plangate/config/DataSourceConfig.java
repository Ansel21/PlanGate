package com.plangate.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Configures isolated dual connection pools:
 * 1) targetDataSource / targetJdbc: locked-down read-only pool (agent_ro, max 5 connections).
 * 2) auditDataSource / auditJdbc: read-write pool restricted to agent_audit persistence.
 */
@Configuration
public class DataSourceConfig {

    @Bean(name = "targetHikariConfig")
    @ConfigurationProperties(prefix = "plangate.datasource.target")
    public HikariConfig targetHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("plangate-target-ro");
        config.setMaximumPoolSize(5);
        config.setReadOnly(true);
        return config;
    }

    @Bean(name = "targetDataSource", destroyMethod = "close")
    public HikariDataSource targetDataSource(
            @Qualifier("targetHikariConfig") HikariConfig targetHikariConfig) {
        targetHikariConfig.setReadOnly(true);
        return new HikariDataSource(targetHikariConfig);
    }

    @Bean(name = "targetJdbc")
    public JdbcTemplate targetJdbc(@Qualifier("targetDataSource") DataSource targetDataSource) {
        return new JdbcTemplate(targetDataSource);
    }

    @Bean(name = "auditHikariConfig")
    @ConfigurationProperties(prefix = "plangate.datasource.audit")
    public HikariConfig auditHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("plangate-audit-rw");
        config.setMaximumPoolSize(5);
        config.setReadOnly(false);
        return config;
    }

    @Bean(name = "auditDataSource", destroyMethod = "close")
    public HikariDataSource auditDataSource(
            @Qualifier("auditHikariConfig") HikariConfig auditHikariConfig) {
        return new HikariDataSource(auditHikariConfig);
    }

    @Bean(name = "auditJdbc")
    public JdbcTemplate auditJdbc(@Qualifier("auditDataSource") DataSource auditDataSource) {
        return new JdbcTemplate(auditDataSource);
    }
}
