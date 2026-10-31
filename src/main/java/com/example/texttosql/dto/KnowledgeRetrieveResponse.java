package com.example.texttosql.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class KnowledgeRetrieveResponse {

    private Integer code;
    private String message;
    private List<KnowledgeChunk> data;
}
