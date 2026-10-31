package com.example.texttosql.service;

import com.example.texttosql.dto.ZhipuAgentRequest;
import com.example.texttosql.dto.ZhipuContent;
import com.example.texttosql.dto.ZhipuMessage;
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
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private final RestTemplate restTemplate;
    private final DynamicSqlExecutor dynamicSqlExecutor;
    private final ObjectMapper objectMapper;
    private final KnowledgeRetrieveService knowledgeRetrieveService;

    @Value("${zhipu.api-url:https://open.bigmodel.cn/api/llm-application/open/v3/application/invoke}")
    private String zhipuApiUrl;

    @Value("${zhipu.api-key}")
    private String zhipuApiKey;

    @Value("${zhipu.app-id}")
    private String zhipuAppId;

    public String processChat(String userMessage) {
        //log.info("已从前端获取提问：" + userMessage);
        log.info("已从前端获取提问: " + userMessage);
        String sql = "";
        String database = "";
        try {
            SchemaLinkingResult schemaLinking = knowledgeRetrieveService.linkSchema(userMessage);
            if (!schemaLinking.verified()) {
                log.warn("Schema Linking 未通过，停止 SQL 生成：{}", schemaLinking.failureReason());
                return "Schema 证据不足，未执行 SQL：" + schemaLinking.failureReason();
            }

            String enrichedMessage = schemaLinking.renderForAgent();
            String rawJson = callZhipuAgent(enrichedMessage);
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return "云端智能体请求成功，但未返回有效数据。";
            }

            String msg = extractMsgFromResponse(rawJson);
            if (msg == null || msg.isEmpty()) {
                return "云端 Agent 返回了数据，但未能找到有效的 msg 内容。";
            }

            sql = extractRawValue(msg, "\"SQL\"", "\"DataBase\"");
            database = extractRawValue(msg, "\"DataBase\"", "\"RecommendedSentence\"");
            String recommend = extractRawValue(msg, "\"RecommendedSentence\"");

            if (sql.isEmpty()) {
                return "未能从返回数据中提取出有效的 SQL。原始内容为：" + msg;
            }

            log.info("成功提取 SQL: {}", sql);
            log.info("成功提取 database: {}", database);

            List<Map<String, Object>> queryResult = dynamicSqlExecutor.execute(database, sql);

            String resultText = (queryResult == null || queryResult.isEmpty())
                    ? "未查询到相关数据"
                    : objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(queryResult);

            return String.format("%s\n\n【执行SQL】\n%s\n\n【查询结果】\n%s\n\n【database】\n%s\n\n【推荐您继续提问】\n%s",
                    schemaLinking.renderForAgent(), sql, resultText, database, recommend);

        } catch (BadSqlGrammarException e) {
            log.error("SQL语法执行异常", e);
            return "AI 生成的 SQL 执行失败，请调整提问方式";
        } catch (Exception e) {
            log.error("SQL执行异常: database={}, sql={}", database, sql, e);
            return "数据库 [" + database + "] 执行失败：" + extractRootCause(e);
        }
    }

    private String callZhipuAgent(String userMessage) {
        log.info("正在发送同步请求至智谱云端智能体: {}", userMessage);

        ZhipuMessage message = new ZhipuMessage("user",
                Collections.singletonList(new ZhipuContent(userMessage, "input")));
        ZhipuAgentRequest requestBody = new ZhipuAgentRequest(
                zhipuAppId, null, false, false, Collections.singletonList(message));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "Bearer " + zhipuApiKey);

        HttpEntity<ZhipuAgentRequest> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<String> responseEntity = restTemplate.postForEntity(zhipuApiUrl, entity, String.class);

        String rawJson = responseEntity.getBody();
        log.info("智谱云端返回的原始 JSON 数据: {}", rawJson);
        return rawJson;
    }

    private String extractMsgFromResponse(String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                return choices.get(0).path("messages").path("content").path("msg").asText();
            }
        } catch (Exception e) {
            log.warn("解析外层响应 JSON 失败", e);
        }
        return "";
    }

    /**
     * 从原始文本中按 key 提取字符串值。
     * key 需带引号，如 "\"SQL\""。有 endKey 则截到 endKey 之前，无则截到末尾。
     */
    private String extractRawValue(String text, String key, String endKey) {
        int keyIdx = text.indexOf(key);
        if (keyIdx == -1) return "";

        int colonIdx = text.indexOf(":", keyIdx);
        if (colonIdx == -1) return "";
        int valueStart = text.indexOf("\"", colonIdx);
        if (valueStart == -1) return "";

        int valueEnd;
        if (endKey != null) {
            valueEnd = text.indexOf(endKey, valueStart + 1);
            if (valueEnd == -1) valueEnd = text.length();
            int lastQuote = text.lastIndexOf("\"", Math.max(0, valueEnd - 1));
            if (lastQuote > valueStart) valueEnd = lastQuote;
        } else {
            valueEnd = text.lastIndexOf("\"");
        }

        if (valueEnd <= valueStart) return "";
        return text.substring(valueStart + 1, valueEnd)
                .replace("\\n", "\n")
                .trim();
    }

    private String extractRawValue(String text, String key) {
        return extractRawValue(text, key, null);
    }

    private String extractRootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }
}
