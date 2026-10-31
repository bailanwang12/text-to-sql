package com.example.texttosql.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class DynamicSqlExecutor {

    private final DynamicDataSourceManager dataSourceManager;

    public List<Map<String, Object>> execute(String databaseName, String sql) {
        DataSource ds = dataSourceManager.getDataSource(databaseName);
        log.info("在数据库 [{}] 上执行 SQL", databaseName);
        return new JdbcTemplate(ds).queryForList(sql);
    }
}
