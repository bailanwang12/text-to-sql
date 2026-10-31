package com.example.texttosql.service;

import com.example.texttosql.dto.KnowledgeChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeRetrieveServiceTest {

    private final KnowledgeRetrieveService service = new KnowledgeRetrieveService(null, new ObjectMapper());

    /** 验证相似表名和缺少表名的片段不能穿透目标表硬过滤。 */
    @Test
    void keepsOnlyChunksWhoseParsedTableEqualsTargetTable() {
        KnowledgeChunk target = chunk("字段: dh_air_mu\\n名称: 东航客座率\\n表名: DM_SFTR_2026_TRANS_TOP20_D");
        KnowledgeChunk similarlyNamed = chunk("字段: dh_air_mu\\n名称: 东航客座率\\n表名: DM_SFTR_2026_TRANS_TOP20_DETAIL");
        KnowledgeChunk tableMissing = chunk("字段: dh_air_mu\\n名称: 东航客座率");

        List<KnowledgeChunk> result = service.filterChunksByExactTable(
                List.of(target, similarlyNamed, tableMissing), "dm_sftr_2026_trans_top20_d");

        assertThat(result).containsExactly(target);
    }

    /** 验证表名比较仅忽略格式与大小写差异，而不进行模糊匹配。 */
    @Test
    void normalizesOnlyFormattingAndCaseForTableComparison() {
        assertThat(KnowledgeRetrieveService.normalizeTableName(" [dm_sftr_2026_trans_top20_d] "))
                .isEqualTo("DM_SFTR_2026_TRANS_TOP20_D");
    }

    /** 验证第一阶段必须用真实存在的指标字段作为选表证据，不能仅依赖时间字段。 */
    @Test
    void requiresVerifiedNonTimeIndicatorEvidenceForTableSelection() throws Exception {
        List<KnowledgeChunk> chunks = List.of(
                chunk("字段: dh_air_mu\n名称: 东航客座率\n表名: DM_SFTR_2026_TRANS_TOP20_D"),
                chunk("字段: sftr_day\n名称: 春运第几天\n表名: DM_SFTR_2026_TRANS_TOP20_D"));
        ObjectMapper mapper = new ObjectMapper();
        JsonNode metricEvidence = mapper.readTree("""
                [{"question_term":"东航客座率","column":"dh_air_mu","meaning":"东航客座率"}]
                """);
        JsonNode timeOnlyEvidence = mapper.readTree("""
                [{"question_term":"春运第二天","column":"sftr_day","meaning":"春运第几天"}]
                """);

        assertThat(service.hasVerifiedIndicatorEvidence(metricEvidence, "查询春运第二天的东航客座率",
                "DM_SFTR_2026_TRANS_TOP20_D", chunks)).isTrue();
        assertThat(service.hasVerifiedIndicatorEvidence(timeOnlyEvidence, "查询春运第二天的东航客座率",
                "DM_SFTR_2026_TRANS_TOP20_D", chunks)).isFalse();
    }

    /** 根据给定文本构造知识库测试片段。 */
    private KnowledgeChunk chunk(String text) {
        KnowledgeChunk chunk = new KnowledgeChunk();
        chunk.setText(text);
        return chunk;
    }
}
