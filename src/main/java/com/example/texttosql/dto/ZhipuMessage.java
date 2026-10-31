package com.example.texttosql.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class ZhipuMessage {
    private String role = "user";
    private List<ZhipuContent> content;
}
