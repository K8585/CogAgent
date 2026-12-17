package cn.edu.ai.api.dto;

import cn.edu.ai.api.dto.enums.AgentMode;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import jakarta.validation.constraints.Pattern;

import java.util.List;

/**
 * 对话请求 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatRequest {

    /** 同一用户会在新会话中沿用userId，省略时只使用当前会话内记忆。 */
    @Pattern(regexp = "[a-zA-Z0-9_-]{1,64}", message = "用户标识格式不正确")
    private String userId;

    /** 会话 ID，为空则新建会话 */
    private String conversationId;

    /** 用户消息 */
    @NotBlank(message = "消息内容不能为空")
    private String message;

    /** 本轮指定的技能名，留空时允许模型自动选择 */
    private String skill;

    /** Agent 模式，默认 ReAct */
    @Builder.Default    // 在使用 @Builder 模式创建对象时，为字段指定默认值
    private AgentMode mode = AgentMode.REACT;

    /** 是否启用 RAG 检索 */
    @Builder.Default
    private boolean enableRag = true;

    /** 指定使用的工具列表，为空则使用全部可用工具 */
    private List<String> tools;

    /** 模型参数覆盖 */
    private ModelOptions modelOptions;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModelOptions {
        private String model;
        private Double temperature;
        private Integer maxTokens;
    }
}
