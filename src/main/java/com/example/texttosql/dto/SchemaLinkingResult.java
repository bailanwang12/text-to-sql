package com.example.texttosql.dto;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 三阶段 Schema Linking 的最终结果，也是唯一允许传给 Text-to-SQL Agent 的 Schema 上下文。
 */
public record SchemaLinkingResult(
        boolean verified,
        String failureReason,
        String targetTable,
        String displayQuestion,
        List<SchemaField> referenceFields) {

    /**
     * 构造一个未通过校验的结果，调用方必须停止后续 SQL 生成。
     *
     * @param reason 拒绝原因
     * @return 未验证的 Schema Linking 结果
     */
    public static SchemaLinkingResult rejected(String reason) {
        return new SchemaLinkingResult(false, reason, "", "", List.of());
    }

    /**
     * 构造一个已通过第三阶段独立证据校验的结果。
     *
     * @param targetTable     锁定的目标物理表
     * @param displayQuestion 保留业务语义的展示问题
     * @param referenceFields 已验证的字段集合
     * @return 可安全用于 SQL 生成的结果
     */
    public static SchemaLinkingResult verified(String targetTable, String displayQuestion,
                                                List<SchemaField> referenceFields) {
        return new SchemaLinkingResult(true, "", targetTable, displayQuestion, List.copyOf(referenceFields));
    }

    /**
     * 按固定格式渲染最终 Agent 的输入，避免模型自行改变字段展示格式。
     *
     * @return “展示问题 + 参考信息”的文本
     */
    public String renderForAgent() {
        return displayQuestion + "\n\n参考信息：\n" + renderReferenceFields();
    }

    /**
     * 将已验证字段渲染为“表名.字段名(中文含义)”的逗号分隔文本。
     *
     * @return 参考字段文本
     */
    public String renderReferenceFields() {
        return referenceFields.stream()
                .map(field -> field.table() + "." + field.column() + "(" + field.meaning() + ")")
                .collect(Collectors.joining(", "));
    }
}
