package cn.edu.ai.agent.service.agent.intent;

import cn.edu.ai.agent.service.skill.SkillRegistry.Summary;
import cn.edu.ai.api.dto.enums.AgentMode;
import cn.edu.ai.infrastructure.llm.ModelRouter;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 意图识别服务
 * 分析用户输入的意图，决定使用哪种 Agent 模式和工具集合
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IntentRecognizer {

    private final ModelRouter modelRouter;

    private static final String INTENT_PROMPT_TEMPLATE = """
            你是一个意图识别引擎。请分析用户的输入，判断用户的意图类别。
            
            意图类别：
            1. SIMPLE_CHAT - 简单的问候或闲聊
            2. KNOWLEDGE_QA - 知识问答，需要检索知识库
            3. TOOL_USE - 需要使用工具（搜索、计算、数据库查询等）
            4. COMPLEX_TASK - 复杂任务，需要多步推理和规划
            5. REASONING - 需要深度推理、权衡证据、自我修正的分析性任务
            
            用户输入: 
            %s
            
            %s
            """;

    /**
     * 识别用户意图
     */
    public IntentResult recognize(String userInput) {
        return recognize(userInput, List.of());
    }

    public IntentResult recognize(String userInput, List<Summary> catalog) {
        log.info("开始意图识别: input={}", truncate(userInput, 100));

        IntentResult ruleResult = ruleBasedRecognize(userInput);
        if (ruleResult != null && catalog.isEmpty()) {
            log.info("规则命中意图: type={}, confidence={}", ruleResult.getIntentType(), ruleResult.getConfidence());
            return ruleResult;
        }
        // 一次调用同时完成分类和技能选择
        IntentResult result = llmBasedRecognize(userInput, catalog);
        if (ruleResult == null) return result;
        ruleResult.setSkill(result.getSkill());
        return ruleResult;
    }

    /**
     * 基于规则的快速意图判断
     */
    private IntentResult ruleBasedRecognize(String userInput) {
        String lower = userInput.toLowerCase().trim();

        if (lower.matches("^(你好|hi|hello|嗨|早上好|下午好|晚上好).*")) {
            return IntentResult.builder()
                    .intentType("SIMPLE_CHAT")
                    .agentMode(AgentMode.DIRECT)
                    .confidence(0.95)
                    .needsRag(false)
                    .suggestedTools(List.of())
                    .build();
        }

        if (lower.contains("计算") || lower.matches(".*\\d+[+\\-*/]\\d+.*")) {
            return IntentResult.builder()
                    .intentType("TOOL_USE")
                    .agentMode(AgentMode.REACT)
                    .confidence(0.9)
                    .needsRag(false)
                    .suggestedTools(List.of("calculator"))
                    .build();
        }

        if (lower.contains("搜索") || lower.contains("查找") || lower.contains("最新") || lower.contains("最近")) {
            return IntentResult.builder()
                    .intentType("TOOL_USE")
                    .agentMode(AgentMode.REACT)
                    .confidence(0.8)
                    .needsRag(false)
                    .suggestedTools(List.of("search"))
                    .build();
        }

        if (lower.contains("查询数据") || lower.contains("sql") || lower.contains("数据库")) {
            return IntentResult.builder()
                    .intentType("TOOL_USE")
                    .agentMode(AgentMode.REACT)
                    .confidence(0.85)
                    .needsRag(false)
                    .suggestedTools(List.of("database_query"))
                    .build();
        }

        return null;
    }

    /**
     * 基于 LLM 的意图识别（兜底方案）
     */
    private IntentResult llmBasedRecognize(String userInput, List<Summary> catalog) {
        try {
            StringBuilder format = new StringBuilder("仅返回意图类别名称。");
            if (!catalog.isEmpty()) {
                format = new StringBuilder("""
                        根据任务选择最适合的一项技能，仅输出 意图类别|技能名。
                        没有明确匹配时输出 意图类别|NONE。可用技能如下：
                        """);
                for (Summary skill : catalog) {
                    format.append(skill.name()).append(" - ").append(skill.description()).append('\n');
                }
            }
            String prompt = String.format(INTENT_PROMPT_TEMPLATE, userInput, format);
            String[] result = modelRouter.call(new Prompt(prompt), "deepseek-v4-flash")
                    .getResult().getOutput().getText().strip().split("\\|", 2);
            String intentType = result[0].strip().toUpperCase();
            String selected = result.length == 2 ? result[1].strip() : "";
            String skill = catalog.stream().map(Summary::name).filter(selected::equals).findFirst().orElse(null);
            AgentMode agentMode = mapToAgentMode(intentType);
            boolean needsRag = "KNOWLEDGE_QA".equals(intentType);
            log.info("LLM 意图识别结果: type={}, mode={}", intentType, agentMode);

            return IntentResult.builder()
                    .skill(skill)
                    .intentType(intentType)
                    .agentMode(agentMode)
                    .confidence(0.8)
                    .needsRag(needsRag)
                    .suggestedTools(List.of())
                    .build();
        } catch (Exception e) {
            log.error("LLM 意图识别失败，使用默认意图", e);
            return IntentResult.builder()
                    .intentType("SIMPLE_CHAT")
                    .agentMode(AgentMode.DIRECT)
                    .confidence(0.5)
                    .needsRag(false)
                    .suggestedTools(List.of())
                    .build();
        }
    }

    private AgentMode mapToAgentMode(String intentType) {
        return switch (intentType) {
            case "SIMPLE_CHAT" -> AgentMode.DIRECT;
            case "COMPLEX_TASK" -> AgentMode.PLANNER;
            case "REASONING" -> AgentMode.REFLECTION;
            default -> AgentMode.REACT;
        };
    }

    private String truncate(String text, int maxLength) {
        if(text.length() <= maxLength) return text;
        return text.substring(0, maxLength) + "...";
    }

    @Data
    @Builder
    public static class IntentResult {
        private String intentType;
        private String skill;
        private AgentMode agentMode;
        private double confidence;
        private boolean needsRag;
        private List<String> suggestedTools;
    }
}
