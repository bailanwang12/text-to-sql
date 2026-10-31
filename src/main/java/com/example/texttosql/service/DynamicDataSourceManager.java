package com.example.texttosql.service;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class DynamicDataSourceManager {

    @Value("${datasource.host}")
    private String host;

    @Value("${datasource.port}")
    private int port;

    @Value("${datasource.username}")
    private String username;

    @Value("${datasource.password}")
    private String password;

    @Value("${datasource.driver-class-name:com.kingbase8.Driver}")
    private String driverClassName;

    @Value("${datasource.default-database}")
    private String defaultDatabase;

    private final ConcurrentHashMap<String, HikariDataSource> cache = new ConcurrentHashMap<>();

    public DataSource getDataSource(String databaseName) {
        String dbName = (databaseName == null || databaseName.isBlank())
                ? defaultDatabase : databaseName.trim();
        return cache.computeIfAbsent(dbName, this::createDataSource);
    }

    private HikariDataSource createDataSource(String databaseName) {
        String url = String.format("jdbc:kingbase8://%s:%d/%s", host, port, databaseName);
        log.info("创建新数据源: {}", url);

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driverClassName);
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10000);
        config.setIdleTimeout(300000);
        config.setMaxLifetime(600000);

        return new HikariDataSource(config);
    }
}
