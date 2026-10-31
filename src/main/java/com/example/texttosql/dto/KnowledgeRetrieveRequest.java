package com.example.texttosql.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeRetrieveRequest {

    private String query;

    @JsonProperty("knowledge_ids")
    private List<String> knowledgeIds;

    @JsonProperty("top_k")
    private Integer topK;

    @JsonProperty("recall_method")
    @Builder.Default
    private String recallMethod = "mixed";

    @JsonProperty("recall_ratio")
    @Builder.Default
    private Integer recallRatio = 80;

    @JsonProperty("rerank_status")
    @Builder.Default
    private Integer rerankStatus = 0;

    @JsonProperty("fractional_threshold")
    @Builder.Default
    private Double fractionalThreshold = 0.2;
}
