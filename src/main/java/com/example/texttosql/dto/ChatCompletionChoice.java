package com.example.texttosql.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChatCompletionChoice {

    private Integer index;
    private ChatCompletionMessage message;

    @JsonProperty("finish_reason")
    private String finishReason;
}
