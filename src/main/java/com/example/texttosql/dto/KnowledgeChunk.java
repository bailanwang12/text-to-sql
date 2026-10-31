package com.example.texttosql.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class KnowledgeChunk {

    private String text;

    private Double score;

    @JsonProperty("doc_name")
    private String docName;

    @JsonProperty("metadata")
    private void unpackMetadata(JsonNode metadata) {
        if (metadata != null && metadata.has("doc_name")) {
            this.docName = metadata.get("doc_name").asText();
        }
    }
}
