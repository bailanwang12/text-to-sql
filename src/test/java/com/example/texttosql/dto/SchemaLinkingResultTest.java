package com.example.texttosql.dto;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaLinkingResultTest {

    /** 验证最终问题和已验证字段按固定格式输出给 Agent 与前端。 */
    @Test
    void rendersTheQuestionAndVerifiedReferenceFieldsInACanonicalFormat() {
        SchemaLinkingResult result = SchemaLinkingResult.verified(
                "DM_SFTR_2026_TRANS_TOP20_D",
                "查看春运第二天（春运第几天）的东航客座率（东航客座率）",
                List.of(
                        new SchemaField("DM_SFTR_2026_TRANS_TOP20_D", "dh_air_mu", "东航客座率"),
                        new SchemaField("DM_SFTR_2026_TRANS_TOP20_D", "sftr_day", "春运第几天")));

        assertThat(result.renderForAgent()).isEqualTo("""
                查看春运第二天（春运第几天）的东航客座率（东航客座率）

                参考信息：
                DM_SFTR_2026_TRANS_TOP20_D.dh_air_mu(东航客座率), DM_SFTR_2026_TRANS_TOP20_D.sftr_day(春运第几天)""");
    }
}
