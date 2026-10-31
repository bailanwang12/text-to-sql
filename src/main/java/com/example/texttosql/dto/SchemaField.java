package com.example.texttosql.dto;

/**
 * 表示已与用户业务概念关联的物理表字段。
 *
 * @param table   物理表名
 * @param column  物理字段名
 * @param meaning 字段中文业务含义
 */
public record SchemaField(String table, String column, String meaning) {
}
