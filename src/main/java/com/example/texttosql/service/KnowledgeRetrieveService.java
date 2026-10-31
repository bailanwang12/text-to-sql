package com.example.texttosql.service;

import com.example.texttosql.dto.ChatCompletionMessage;
import com.example.texttosql.dto.ChatCompletionRequest;
import com.example.texttosql.dto.ChatCompletionResponse;
import com.example.texttosql.dto.KnowledgeChunk;
import com.example.texttosql.dto.KnowledgeRetrieveRequest;
import com.example.texttosql.dto.KnowledgeRetrieveResponse;
import com.example.texttosql.dto.SchemaField;
import com.example.texttosql.dto.SchemaLinkingResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 在调用 Text-to-SQL Agent 前执行三阶段 Schema Linking。
 *
 * <p>知识库以 XLSX 单行单切片构建，因此每一行都必须带有表名。每轮检索后均由 Java
 * 对表名做规范化后的精确比较；相似表名或无关表的字段不能进入最终 SQL Agent。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeRetrieveService {

    private static final int MAX_RETRIES = 3;
    private static final int RETRIEVAL_TOP_K = 20;
    private static final double MIN_TABLE_CONFIDENCE = 0.75D;
    private static final Pattern TABLE_NAME_PATTERN = Pattern.compile(
            "(?im)(?:表名|表名称|table\\s*name)\\s*[：:]\\s*[`'\\\"\\[]*([A-Za-z][A-Za-z0-9_$]*(?:\\.[A-Za-z][A-Za-z0-9_$]*)?)[`'\\\"\\]]*");
    private static final Pattern COLUMN_NAME_PATTERN = Pattern.compile(
            "(?im)(?:字段名|字段|列名|column(?:\\s*name)?)\\s*[：:]\\s*[`'\\\"\\[]*([A-Za-z_][A-Za-z0-9_$]*)[`'\\\"\\]]*");
    private static final Pattern PHYSICAL_IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");
    private static final Pattern SPRING_FESTIVAL_DAY_PATTERN = Pattern.compile("春运第[^，。,.\\s]{1,8}天");
    private static final Pattern TIME_ONLY_TERM_PATTERN = Pattern.compile(
            "(?i)(?:.*(?:时间|日期|年|月|日|天|周|季度|春运|今天|明天|昨天|昨日|时段|时刻).*)|(?:第.+天)");

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    @Value("${zhipu.api-key}")
    private String apiKey;

    @Value("${zhipu.knowledge-id}")
    private String knowledgeId;

    @Value("${zhipu.retrieval-url:https://open.bigmodel.cn/api/llm-application/open/knowledge/retrieve}")
    private String retrievalUrl;

    @Value("${zhipu.model-api-url:https://open.bigmodel.cn/api/paas/v4/chat/completions}")
    private String modelApiUrl;

    /**
     * 执行完整的三阶段关联流程。
     * 第一阶段选表，第二阶段在该表内选字段，第三阶段以新检索结果独立校验。
     * 校验失败时返回拒绝结果，调用方不得退回跨表 RAG 继续生成 SQL。
     *
     * @param userQuestion 用户原始问题
     * @return 已验证的 Schema 上下文，或携带失败原因的拒绝结果
     */
    public SchemaLinkingResult linkSchema(String userQuestion) {
        try {
            StageOneResult stageOne = locateTargetTable(userQuestion);
            if (!stageOne.accepted()) {
                return SchemaLinkingResult.rejected(stageOne.reason());
            }

            StageTwoResult stageTwo = locateFields(userQuestion, stageOne.targetTable());
            if (!stageTwo.accepted()) {
                return SchemaLinkingResult.rejected(stageTwo.reason());
            }

            return verifyFields(userQuestion, stageOne.targetTable(), stageTwo);
        } catch (Exception e) {
            log.error("三阶段 Schema Linking 执行失败", e);
            return SchemaLinkingResult.rejected("Schema Linking 服务调用失败：" + rootMessage(e));
        }
    }

    /**
     * 第一阶段：从原始问题召回的片段中选出唯一的目标表。
     * 模型返回的表名必须真实出现在片段中、置信度达到阈值，且必须提供核心指标的原始字段证据。
     *
     * @param userQuestion 用户原始问题
     * @return 目标表定位结果
     */
    private StageOneResult locateTargetTable(String userQuestion) {
        List<KnowledgeChunk> chunks = retrieveChunks(userQuestion, RETRIEVAL_TOP_K);
        Map<String, String> candidateTables = extractCandidateTables(chunks);
        if (candidateTables.isEmpty()) {
            return StageOneResult.rejected("第一阶段未从知识库片段中解析到表名");
        }

        List<String> sortedCandidateTables = candidateTables.values().stream().sorted().toList();
        String response = completeJson(buildTableSelectionPrompt(userQuestion, sortedCandidateTables, chunks));
        Optional<JsonNode> json = parseJsonObject(response);
        if (json.isEmpty()) {
            return StageOneResult.rejected("第一阶段表定位模型未返回有效 JSON");
        }

        String targetTable = json.get().path("target_table").asText("");
        double confidence = json.get().path("confidence").asDouble(0D);
        String normalized = normalizeTableName(targetTable);
        if (!candidateTables.containsKey(normalized)) {
            return StageOneResult.rejected("第一阶段返回的目标表不在 RAG 原始证据中");
        }
        if (confidence < MIN_TABLE_CONFIDENCE) {
            return StageOneResult.rejected("第一阶段目标表置信度不足（" + confidence + "）");
        }

        String canonicalTable = candidateTables.get(normalized);
        if (!hasVerifiedIndicatorEvidence(json.get().path("indicator_evidence"), userQuestion, canonicalTable, chunks)) {
            return StageOneResult.rejected("第一阶段目标表缺少核心指标字段的原始证据");
        }

        log.info("Schema Linking 第一阶段完成：targetTable={}, confidence={}, indicatorEvidence=true",
                canonicalTable, confidence);
        return StageOneResult.accepted(canonicalTable);
    }

    /**
     * 第二阶段：使用“目标表 + 原始问题”重新检索，并在硬过滤后的证据中定位字段。
     * 同时生成不包含物理字段名的纯业务语义改写问题，供第三阶段独立检索使用。
     *
     * @param userQuestion 用户原始问题
     * @param targetTable  第一阶段锁定的物理表名
     * @return 字段候选和语义改写结果
     */
    private StageTwoResult locateFields(String userQuestion, String targetTable) {
        String retrievalQuery = "目标表：" + targetTable + "。用户问题：" + userQuestion
                + "。仅检索该表中与问题相关的字段定义、业务含义、时间口径和枚举说明。";
        List<KnowledgeChunk> retrieved = retrieveChunks(retrievalQuery, RETRIEVAL_TOP_K);
        List<KnowledgeChunk> filtered = filterChunksByExactTable(retrieved, targetTable);
        if (filtered.isEmpty()) {
            return StageTwoResult.rejected("第二阶段目标表缺少字段证据");
        }

        String response = completeJson(buildFieldSelectionPrompt(userQuestion, targetTable, filtered));
        Optional<JsonNode> json = parseJsonObject(response);
        if (json.isEmpty()) {
            return StageTwoResult.rejected("第二阶段字段定位模型未返回有效 JSON");
        }
        if (!sameTable(targetTable, json.get().path("target_table").asText(""))) {
            return StageTwoResult.rejected("第二阶段返回了与目标表不一致的字段");
        }

        List<SchemaField> fields = parseFields(json.get().path("field_bindings"), targetTable);
        if (fields.isEmpty()) {
            return StageTwoResult.rejected("第二阶段未定位到字段");
        }
        if (!json.get().path("missing_terms").isMissingNode()
                && json.get().path("missing_terms").isArray()
                && !json.get().path("missing_terms").isEmpty()) {
            return StageTwoResult.rejected("第二阶段仍有未解决的业务概念：" + json.get().path("missing_terms"));
        }

        for (SchemaField field : fields) {
            if (!fieldExistsInEvidence(field, filtered)) {
                return StageTwoResult.rejected("第二阶段字段 " + field.column() + " 未出现在目标表原始证据中");
            }
        }

        String semanticQuery = json.get().path("semantic_rewritten_query").asText("").trim();
        if (semanticQuery.isBlank()) {
            return StageTwoResult.rejected("第二阶段未生成语义改写问题");
        }
        if (containsAnyPhysicalColumn(semanticQuery, fields)) {
            return StageTwoResult.rejected("第二阶段语义改写包含物理字段名，无法进行独立验证");
        }

        log.info("Schema Linking 第二阶段完成：targetTable={}, fields={}", targetTable, fields.size());
        return StageTwoResult.accepted(semanticQuery, fields);
    }

    /**
     * 第三阶段：用新的 RAG 片段独立验证第二阶段的字段候选。
     * 本方法只在每个字段均能在新证据中找到、表名一致且时间表达未被篡改时才返回通过结果。
     *
     * @param userQuestion 用户原始问题
     * @param targetTable  已锁定的物理表名
     * @param stageTwo     第二阶段的字段候选与语义问题
     * @return 最终 Schema Linking 结果
     */
    private SchemaLinkingResult verifyFields(String userQuestion, String targetTable, StageTwoResult stageTwo) {
        String retrievalQuery = "目标表：" + targetTable + "。验证问题：" + stageTwo.semanticQuery()
                + "。仅检索该表中与上述业务语义相关的字段定义、业务含义和时间口径。";
        List<KnowledgeChunk> retrieved = retrieveChunks(retrievalQuery, RETRIEVAL_TOP_K);
        List<KnowledgeChunk> evidence = filterChunksByExactTable(retrieved, targetTable);
        if (evidence.isEmpty()) {
            return SchemaLinkingResult.rejected("第三阶段目标表缺少独立验证证据");
        }

        String response = completeJson(buildVerificationPrompt(userQuestion, targetTable, stageTwo, evidence));
        Optional<JsonNode> json = parseJsonObject(response);
        if (json.isEmpty()) {
            return SchemaLinkingResult.rejected("第三阶段校验模型未返回有效 JSON");
        }
        if (!json.get().path("pass").asBoolean(false)) {
            return SchemaLinkingResult.rejected("第三阶段校验未通过：" + json.get().path("missing_evidence"));
        }

        List<SchemaField> validatedFields = parseReferenceFields(json.get().path("reference_fields"), targetTable);
        if (!samePhysicalFields(stageTwo.fields(), validatedFields)) {
            return SchemaLinkingResult.rejected("第三阶段校验结果与第二阶段候选字段不一致");
        }
        for (SchemaField field : stageTwo.fields()) {
            if (!fieldExistsInEvidence(field, evidence)) {
                return SchemaLinkingResult.rejected("第三阶段缺少字段 " + field.column() + " 的独立 RAG 证据");
            }
        }

        String displayQuestion = json.get().path("display_question").asText("").trim();
        if (displayQuestion.isBlank()) {
            return SchemaLinkingResult.rejected("第三阶段未返回展示问题");
        }
        if (!preservesSpringFestivalDay(userQuestion, displayQuestion)) {
            return SchemaLinkingResult.rejected("第三阶段展示问题未保留用户原始春运日期表达");
        }

        log.info("Schema Linking 第三阶段校验通过：targetTable={}, fields={}", targetTable, stageTwo.fields().size());
        // Use the stage-two fields (already evidence checked) to make output order and meanings deterministic.
        return SchemaLinkingResult.verified(targetTable, displayQuestion, stageTwo.fields());
    }

    /**
     * 调用智谱知识库检索接口，并在临时网络失败时进行指数退避重试。
     *
     * @param query 检索问题
     * @param topK  期望返回的最大片段数
     * @return 原始知识库片段；接口连续失败时抛出异常
     */
    List<KnowledgeChunk> retrieveChunks(String query, int topK) {
        KnowledgeRetrieveRequest requestBody = KnowledgeRetrieveRequest.builder()
                .query(query)
                .knowledgeIds(List.of(knowledgeId))
                .topK(topK)
                .build();

        HttpHeaders headers = authorizationHeaders();
        HttpEntity<KnowledgeRetrieveRequest> entity = new HttpEntity<>(requestBody, headers);

        Exception lastError = null;
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            try {
                ResponseEntity<KnowledgeRetrieveResponse> response = restTemplate.postForEntity(
                        retrievalUrl, entity, KnowledgeRetrieveResponse.class);
                KnowledgeRetrieveResponse result = response.getBody();
                if (result == null || result.getCode() == null || result.getCode() != 200) {
                    String message = result == null ? "未知错误" : result.getMessage();
                    throw new IllegalStateException("知识库检索失败：" + message);
                }
                List<KnowledgeChunk> chunks = result.getData() == null ? Collections.emptyList() : result.getData();
                log.info("知识库检索完成：queryLength={}, chunkCount={}", query.length(), chunks.size());
                return chunks;
            } catch (Exception e) {
                lastError = e;
                if (attempt < MAX_RETRIES - 1) {
                    long waitSeconds = 1L << attempt;
                    log.warn("知识库检索失败（{}/{}），{} 秒后重试：{}", attempt + 1, MAX_RETRIES,
                            waitSeconds, e.getMessage());
                    try {
                        Thread.sleep(waitSeconds * 1000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new IllegalStateException("知识库检索失败", lastError);
    }

    /**
     * 按目标表执行硬过滤。
     * 仅当片段中恰好能解析出一个表名，且其规范化结果与目标表完全相等时才保留；绝不使用子串匹配。
     *
     * @param chunks      原始检索片段
     * @param targetTable 目标物理表名
     * @return 满足硬约束的片段列表
     */
    List<KnowledgeChunk> filterChunksByExactTable(List<KnowledgeChunk> chunks, String targetTable) {
        String normalizedTarget = normalizeTableName(targetTable);
        List<KnowledgeChunk> filtered = new ArrayList<>();
        for (KnowledgeChunk chunk : chunks) {
            Set<String> tables = extractTableNames(chunk == null ? "" : chunk.getText());
            if (tables.size() == 1 && tables.contains(normalizedTarget)) {
                filtered.add(chunk);
            }
        }
        log.info("目标表硬过滤：targetTable={}, retrieved={}, retained={}", targetTable, chunks.size(), filtered.size());
        return filtered;
    }

    /**
     * 规范化表名的大小写、空白和常见引用符号，以支持大小写不同但物理表相同的精确比较。
     * 不会使用前缀、后缀或子串进行模糊匹配。
     *
     * @param tableName 原始表名
     * @return 规范化后的大写表名；空值返回空字符串
     */
    static String normalizeTableName(String tableName) {
        if (tableName == null) {
            return "";
        }
        return tableName.trim()
                .replace("`", "")
                .replace("\"", "")
                .replace("[", "")
                .replace("]", "")
                .replaceAll("\\s+", "")
                .toUpperCase(Locale.ROOT);
    }

    /**
     * 从第一阶段的原始片段中提取候选表，并以规范化表名去重。
     *
     * @param chunks 原始 RAG 片段
     * @return “规范化表名 -> 用于后续流程的表名”映射
     */
    private Map<String, String> extractCandidateTables(List<KnowledgeChunk> chunks) {
        Map<String, String> tables = new LinkedHashMap<>();
        for (KnowledgeChunk chunk : chunks) {
            for (String table : extractTableNames(chunk == null ? "" : chunk.getText())) {
                tables.putIfAbsent(table, table);
            }
        }
        return tables;
    }

    /**
     * 从单个 XLSX 行切片文本中解析“表名：xxx”形式的物理表名。
     *
     * @param text 片段文本
     * @return 去重后的规范化表名集合
     */
    private Set<String> extractTableNames(String text) {
        Set<String> tables = new LinkedHashSet<>();
        Matcher matcher = TABLE_NAME_PATTERN.matcher(text == null ? "" : text);
        while (matcher.find()) {
            String table = normalizeTableName(matcher.group(1));
            if (!table.isBlank()) {
                tables.add(table);
            }
        }
        return tables;
    }

    /**
     * 从单个 XLSX 行切片文本中解析“字段：xxx”等形式的物理字段名。
     *
     * @param text 片段文本
     * @return 去重后的规范化字段名集合
     */
    private Set<String> extractColumnNames(String text) {
        Set<String> columns = new LinkedHashSet<>();
        Matcher matcher = COLUMN_NAME_PATTERN.matcher(text == null ? "" : text);
        while (matcher.find()) {
            String column = normalizeColumnName(matcher.group(1));
            if (!column.isBlank()) {
                columns.add(column);
            }
        }
        return columns;
    }

    /**
     * 解析第二阶段模型返回的字段绑定，并剔除非法、缺少语义或重复的字段。
     *
     * @param fieldBindings 模型输出的 field_bindings 节点
     * @param targetTable   已锁定的目标表
     * @return 格式合法的候选字段
     */
    private List<SchemaField> parseFields(JsonNode fieldBindings, String targetTable) {
        if (!fieldBindings.isArray()) {
            return List.of();
        }
        List<SchemaField> fields = new ArrayList<>();
        Set<String> seenColumns = new LinkedHashSet<>();
        for (JsonNode binding : fieldBindings) {
            String column = normalizeColumnName(binding.path("column").asText(""));
            String meaning = binding.path("meaning").asText("").trim();
            if (!isPhysicalColumn(column) || meaning.isBlank() || !seenColumns.add(column)) {
                continue;
            }
            fields.add(new SchemaField(targetTable, column, meaning));
        }
        return fields;
    }

    /**
     * 解析第三阶段模型返回的参考字段，并验证每个字段仍指向目标表。
     *
     * @param referenceFields 模型输出的 reference_fields 节点
     * @param targetTable     已锁定的目标表
     * @return 格式合法的已验证字段
     */
    private List<SchemaField> parseReferenceFields(JsonNode referenceFields, String targetTable) {
        if (!referenceFields.isArray()) {
            return List.of();
        }
        List<SchemaField> fields = new ArrayList<>();
        Set<String> seenColumns = new LinkedHashSet<>();
        for (JsonNode field : referenceFields) {
            String table = field.path("table").asText("");
            String column = normalizeColumnName(field.path("column").asText(""));
            String meaning = field.path("meaning").asText("").trim();
            if (!sameTable(targetTable, table) || !isPhysicalColumn(column) || meaning.isBlank()
                    || !seenColumns.add(column)) {
                continue;
            }
            fields.add(new SchemaField(targetTable, column, meaning));
        }
        return fields;
    }

    /**
     * 校验第一阶段返回的核心指标证据。
     * 指标术语必须真实出现于用户问题、不能只是时间表达，且其字段必须存在于目标表的原始 RAG 片段中。
     * 该校验用于阻止仅因“日期、春运第几天”等低区分度字段被选中的表通过第一阶段。
     *
     * @param indicatorEvidence 模型输出的 indicator_evidence 节点
     * @param userQuestion      用户原始问题
     * @param targetTable       第一阶段选择的目标表
     * @param chunks            第一阶段原始 RAG 片段
     * @return 至少存在一条可验证的核心指标证据时返回 true
     */
    boolean hasVerifiedIndicatorEvidence(JsonNode indicatorEvidence, String userQuestion,
                                         String targetTable, List<KnowledgeChunk> chunks) {
        if (!indicatorEvidence.isArray()) {
            return false;
        }
        for (JsonNode binding : indicatorEvidence) {
            String questionTerm = binding.path("question_term").asText("").trim();
            String column = normalizeColumnName(binding.path("column").asText(""));
            String meaning = binding.path("meaning").asText("").trim();
            if (questionTerm.isBlank() || isTimeOnlyTerm(questionTerm) || !userQuestion.contains(questionTerm)
                    || !isPhysicalColumn(column) || meaning.isBlank() || !hasSemanticOverlap(questionTerm, meaning)) {
                continue;
            }
            if (fieldExistsInEvidence(new SchemaField(targetTable, column, meaning), chunks)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断一个候选字段是否真实出现在目标表的 RAG 原始片段中。
     * 该检查同时校验表名和字段名，避免仅凭字段同名误判。
     *
     * @param field  待验证字段
     * @param chunks 已经过表名硬过滤的片段
     * @return 存在对应原始证据时返回 true
     */
    private boolean fieldExistsInEvidence(SchemaField field, List<KnowledgeChunk> chunks) {
        String targetTable = normalizeTableName(field.table());
        String targetColumn = normalizeColumnName(field.column());
        return chunks.stream().anyMatch(chunk -> {
            String text = chunk == null ? "" : chunk.getText();
            return extractTableNames(text).size() == 1
                    && extractTableNames(text).contains(targetTable)
                    && extractColumnNames(text).contains(targetColumn);
        });
    }

    /**
     * 判断一个模型标记为“指标”的术语是否只是时间条件。
     * 时间条件可以作为辅助证据，但不能单独决定第一阶段的目标表。
     *
     * @param term 模型从用户问题中提取的术语
     * @return 术语属于纯时间表达时返回 true
     */
    private boolean isTimeOnlyTerm(String term) {
        return TIME_ONLY_TERM_PATTERN.matcher(term).matches();
    }

    /**
     * 对比用户术语和字段中文含义是否存在直接的包含关系。
     * 该轻量校验避免模型将“东航客座率”等指标术语错误绑定到“春运第几天”等时间字段。
     *
     * @param questionTerm 用户问题中的核心术语
     * @param meaning      字段中文业务含义
     * @return 两者存在直接语义文本重叠时返回 true
     */
    private boolean hasSemanticOverlap(String questionTerm, String meaning) {
        String normalizedTerm = normalizeBusinessText(questionTerm);
        String normalizedMeaning = normalizeBusinessText(meaning);
        return !normalizedTerm.isBlank() && !normalizedMeaning.isBlank()
                && (normalizedTerm.contains(normalizedMeaning) || normalizedMeaning.contains(normalizedTerm));
    }

    /**
     * 移除业务文本中的空白和常见标点，用于执行不区分格式的术语重叠比较。
     *
     * @param text 原始业务文本
     * @return 规范化后的业务文本
     */
    private String normalizeBusinessText(String text) {
        return text == null ? "" : text.replaceAll("[\\s，,。；;：:（）()【】\\[\\]]", "").toLowerCase(Locale.ROOT);
    }

    /**
     * 比较第二、三阶段的物理字段集合是否完全一致，不允许第三阶段遗漏或新增字段。
     *
     * @param expected 第二阶段候选字段
     * @param actual   第三阶段校验字段
     * @return 两个字段集合完全一致时返回 true
     */
    private boolean samePhysicalFields(List<SchemaField> expected, List<SchemaField> actual) {
        if (expected.size() != actual.size()) {
            return false;
        }
        Set<String> expectedKeys = physicalFieldKeys(expected);
        Set<String> actualKeys = physicalFieldKeys(actual);
        return expectedKeys.equals(actualKeys) && expectedKeys.size() == expected.size();
    }

    /**
     * 将字段列表转换为“规范化表名.规范化字段名”集合，供集合级比较使用。
     *
     * @param fields 字段列表
     * @return 字段唯一键集合
     */
    private Set<String> physicalFieldKeys(Collection<SchemaField> fields) {
        Set<String> keys = new LinkedHashSet<>();
        for (SchemaField field : fields) {
            keys.add(normalizeTableName(field.table()) + "." + normalizeColumnName(field.column()));
        }
        return keys;
    }

    /**
     * 比较两个表名在规范化后是否相同。
     *
     * @param left  第一个表名
     * @param right 第二个表名
     * @return 两个非空表名规范化后完全相等时返回 true
     */
    private boolean sameTable(String left, String right) {
        return !normalizeTableName(left).isBlank() && normalizeTableName(left).equals(normalizeTableName(right));
    }

    /**
     * 规范化字段名的大小写和常见引用符号。
     *
     * @param columnName 原始字段名
     * @return 规范化后的小写字段名；空值返回空字符串
     */
    private String normalizeColumnName(String columnName) {
        if (columnName == null) {
            return "";
        }
        return columnName.trim()
                .replace("`", "")
                .replace("\"", "")
                .replace("[", "")
                .replace("]", "")
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 判断字符串是否是允许作为数据库物理字段名的标识符。
     *
     * @param value 待判断字符串
     * @return 符合字段命名规则时返回 true
     */
    private boolean isPhysicalColumn(String value) {
        return PHYSICAL_IDENTIFIER_PATTERN.matcher(value).matches();
    }

    /**
     * 检查第二阶段的语义改写是否意外泄露候选物理字段名。
     * 若泄露，第三阶段检索会产生确认偏差，因此必须拒绝该改写。
     *
     * @param semanticQuery 语义改写问题
     * @param fields        候选物理字段
     * @return 包含任一物理字段名时返回 true
     */
    private boolean containsAnyPhysicalColumn(String semanticQuery, List<SchemaField> fields) {
        for (SchemaField field : fields) {
            Pattern pattern = Pattern.compile("(?i)(?<![A-Za-z0-9_$])" + Pattern.quote(field.column())
                    + "(?![A-Za-z0-9_$])");
            if (pattern.matcher(semanticQuery).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 验证展示问题是否保留了用户输入中的“春运第几天”时间表达。
     * 未包含该表达的普通问题不受此特定规则限制。
     *
     * @param originalQuestion 用户原始问题
     * @param displayQuestion  第三阶段生成的展示问题
     * @return 时间表达未被改写时返回 true
     */
    private boolean preservesSpringFestivalDay(String originalQuestion, String displayQuestion) {
        Matcher matcher = SPRING_FESTIVAL_DAY_PATTERN.matcher(originalQuestion);
        return !matcher.find() || displayQuestion.contains(matcher.group());
    }

    /**
     * 调用 GLM 模型完成一个要求 JSON 输出的 Schema Linking 子任务。
     *
     * @param prompt 子任务提示词
     * @return 模型返回的原始文本
     */
    private String completeJson(String prompt) {
        ChatCompletionRequest requestBody = ChatCompletionRequest.builder()
                .model("glm-4-flash-250414")
                .messages(List.of(ChatCompletionMessage.builder().role("user").content(prompt).build()))
                .stream(false)
                .build();
        HttpEntity<ChatCompletionRequest> entity = new HttpEntity<>(requestBody, authorizationHeaders());
        ResponseEntity<ChatCompletionResponse> response = restTemplate.postForEntity(
                modelApiUrl, entity, ChatCompletionResponse.class);
        ChatCompletionResponse result = response.getBody();
        if (result == null || result.getChoices() == null || result.getChoices().isEmpty()
                || result.getChoices().get(0).getMessage() == null) {
            throw new IllegalStateException("Schema Linking 模型返回为空");
        }
        return result.getChoices().get(0).getMessage().getContent();
    }

    /**
     * 从模型输出中提取一个 JSON 对象，兼容模型偶尔添加的 Markdown 代码围栏。
     *
     * @param modelOutput 模型原始输出
     * @return 成功解析时返回 JSON 节点，否则返回空
     */
    private Optional<JsonNode> parseJsonObject(String modelOutput) {
        if (modelOutput == null || modelOutput.isBlank()) {
            return Optional.empty();
        }
        String text = modelOutput.trim();
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNewline >= 0 && lastFence > firstNewline) {
                text = text.substring(firstNewline + 1, lastFence).trim();
            }
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end < start) {
            return Optional.empty();
        }
        try {
            JsonNode node = objectMapper.readTree(text.substring(start, end + 1));
            return node.isObject() ? Optional.of(node) : Optional.empty();
        } catch (Exception e) {
            log.warn("Schema Linking 模型输出不是合法 JSON：{}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 构造第一阶段的表选择提示词，明确限制模型只能从已解析候选表中选择，
     * 并要求以核心指标而非低区分度的时间字段作为选表依据。
     *
     * @param userQuestion    用户原始问题
     * @param candidateTables RAG 片段中真实存在的候选表
     * @param chunks          原始 RAG 片段
     * @return 表选择提示词
     */
    private String buildTableSelectionPrompt(String userQuestion, Collection<String> candidateTables,
                                             List<KnowledgeChunk> chunks) {
        return """
                你是 Schema Linking 的第一阶段：目标表定位器。
                只能依据下面的 RAG 原始片段选择一张最适合回答用户问题的表。
                target_table 必须逐字从“候选表名”中选择，禁止创造表名；若证据不足，target_table 置空且 confidence 为 0。
                选表优先级必须是：核心指标/业务对象 > 时间维度。客座率、数量、金额、比例、状态等指标必须优先于日期、月份、春运第几天等时间字段。
                时间字段在多张表中往往重复，只能作为辅助证据；某张表若仅匹配时间维度、不能证明包含核心指标，必须排除。
                indicator_evidence 必须给出至少一个直接对应用户核心指标或业务对象的字段，并且该字段必须真实出现在 RAG 原始片段中。
                indicator_evidence 中的 question_term 必须原样来自用户问题，禁止填写日期、春运第几天等纯时间表达。
                仅输出一个 JSON 对象，不要 Markdown、解释或 SQL。

                输出契约：
                {"target_table":"", "confidence":0.0, "indicator_evidence":[{"question_term":"", "column":"", "meaning":""}], "time_evidence":[{"question_term":"", "column":"", "meaning":""}], "reason":""}

                用户问题：
                <<<%s>>>

                候选表名：
                %s

                RAG 原始片段：
                %s
                """.formatted(userQuestion, String.join(", ", candidateTables), renderChunks(chunks));
    }

    /**
     * 构造第二阶段字段定位提示词，并强调字段只能来自目标表的硬过滤证据。
     *
     * @param userQuestion 用户原始问题
     * @param targetTable  目标表名
     * @param chunks       已硬过滤的证据片段
     * @return 字段定位提示词
     */
    private String buildFieldSelectionPrompt(String userQuestion, String targetTable, List<KnowledgeChunk> chunks) {
        return """
                你是 Schema Linking 的第二阶段：目标表内字段定位器。
                目标表已被硬约束为 %s。只能使用下面“已硬过滤证据”中真实出现的字段。
                不得引入其他表、不得猜测字段。semantic_rewritten_query 只能使用业务中文语义，严禁出现任何物理字段名。
                如果某个用户业务概念没有证据，写入 missing_terms。
                仅输出一个 JSON 对象，不要 Markdown、解释或 SQL。

                输出契约：
                {"target_table":"%s", "field_bindings":[{"question_term":"", "column":"", "meaning":""}], "semantic_rewritten_query":"", "missing_terms":[]}

                用户问题：
                <<<%s>>>

                已硬过滤证据：
                %s
                """.formatted(targetTable, targetTable, userQuestion, renderChunks(chunks));
    }

    /**
     * 构造第三阶段独立证据校验提示词。
     * 候选字段仅在检索完成后提供给校验模型，不会参与第三阶段 RAG 查询。
     *
     * @param userQuestion 用户原始问题
     * @param targetTable  目标表名
     * @param stageTwo     第二阶段输出
     * @param evidence     第三阶段硬过滤后的独立证据
     * @return 证据校验提示词
     */
    private String buildVerificationPrompt(String userQuestion, String targetTable, StageTwoResult stageTwo,
                                           List<KnowledgeChunk> evidence) {
        return """
                你是 Schema Linking 的第三阶段：独立证据校验器。
                目标表被硬约束为 %s。必须仅使用“第三阶段独立 RAG 证据”校验第二阶段候选字段，不能创造字段。
                只有当每个候选字段都确实出现在独立证据中、且其语义能覆盖用户问题时，pass 才为 true。
                display_question 应使用第二阶段的语义改写；必须保留用户原始的时间表达（例如“春运第二天”不能改成“春运第一天”）。
                reference_fields 必须与候选字段集合完全一致；不通过时列出 missing_evidence。
                仅输出一个 JSON 对象，不要 Markdown、解释或 SQL。

                输出契约：
                {"pass":false, "display_question":"", "reference_fields":[{"table":"%s", "column":"", "meaning":""}], "missing_evidence":[]}

                用户原始问题：
                <<<%s>>>

                第二阶段纯语义改写：
                <<<%s>>>

                第二阶段候选字段：
                %s

                第三阶段独立 RAG 证据（已硬过滤）：
                %s
                """.formatted(targetTable, targetTable, userQuestion, stageTwo.semanticQuery(),
                renderFields(stageTwo.fields()), renderChunks(evidence));
    }

    /**
     * 将原始 RAG 片段按序号拼接，供模型在提示词中引用。
     *
     * @param chunks RAG 片段
     * @return 带片段序号的文本
     */
    private String renderChunks(List<KnowledgeChunk> chunks) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunk chunk = chunks.get(i);
            result.append("[片段").append(i + 1).append("]\n")
                    .append(chunk == null || chunk.getText() == null ? "" : chunk.getText())
                    .append("\n");
        }
        return result.toString();
    }

    /**
     * 将候选字段渲染为可读的“表.字段(含义)”列表，供第三阶段校验模型比对。
     *
     * @param fields 候选字段
     * @return 字段列表文本
     */
    private String renderFields(List<SchemaField> fields) {
        StringBuilder result = new StringBuilder();
        for (SchemaField field : fields) {
            result.append(field.table()).append('.').append(field.column())
                    .append('(').append(field.meaning()).append(")\n");
        }
        return result.toString();
    }

    /**
     * 创建智谱接口共用的 JSON 与 Bearer 鉴权请求头。
     *
     * @return 已设置内容类型和鉴权信息的请求头
     */
    private HttpHeaders authorizationHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "Bearer " + apiKey);
        return headers;
    }

    /**
     * 从异常链中提取最内层异常消息，用于向调用方返回可读的失败原因。
     *
     * @param throwable 原始异常
     * @return 根因消息；无消息时返回异常类型名
     */
    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    /**
     * 第一阶段的内部结果：目标表是否已被可靠锁定。
     */
    private record StageOneResult(boolean accepted, String targetTable, String reason) {
        /**
         * 创建第一阶段通过结果。
         *
         * @param targetTable 已锁定表名
         * @return 第一阶段通过结果
         */
        static StageOneResult accepted(String targetTable) {
            return new StageOneResult(true, targetTable, "");
        }

        /**
         * 创建第一阶段拒绝结果。
         *
         * @param reason 拒绝原因
         * @return 第一阶段拒绝结果
         */
        static StageOneResult rejected(String reason) {
            return new StageOneResult(false, "", reason);
        }
    }

    /**
     * 第二阶段的内部结果：纯语义问题与经过原始证据校验的候选字段。
     */
    private record StageTwoResult(boolean accepted, String reason, String semanticQuery, List<SchemaField> fields) {
        /**
         * 创建第二阶段通过结果。
         *
         * @param semanticQuery 不含物理字段名的语义改写问题
         * @param fields        候选字段
         * @return 第二阶段通过结果
         */
        static StageTwoResult accepted(String semanticQuery, List<SchemaField> fields) {
            return new StageTwoResult(true, "", semanticQuery, List.copyOf(fields));
        }

        /**
         * 创建第二阶段拒绝结果。
         *
         * @param reason 拒绝原因
         * @return 第二阶段拒绝结果
         */
        static StageTwoResult rejected(String reason) {
            return new StageTwoResult(false, reason, "", List.of());
        }
    }
}
