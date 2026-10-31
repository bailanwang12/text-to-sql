package com.example.texttosql.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class ZhipuAgentRequest {
    @JsonProperty("app_id")
    private String appId;
    @JsonProperty("conversation_id")
    private String conversationId;
    private boolean stream = false;
    @JsonProperty("send_log_event")
    private boolean sendLogEvent = false;
    private List<ZhipuMessage> messages;
}
