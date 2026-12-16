package cn.edu.ai.agent.service.skill;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 启动时读取可信技能包。请求只能按已注册的名称选择技能。 */
@Slf4j
@Component
public class SkillRegistry {
    private static final Pattern HEADER = Pattern.compile("(?s)^\\uFEFF?---\\R(.*?)\\R---\\R(.+)$");
    private static final Pattern COMMAND = Pattern.compile("(?s)^/skill(?:\\s+|$)(\\S*)\\s*(.*)$");
    private final Map<String, Skill> skills = new TreeMap<>();

    public record Summary(String name, String description) {}
    public record Selection(String message, String name) {}
    private record Skill(Summary summary, String body) {}

    public SkillRegistry(@Value("classpath*:skills/*/SKILL.md") Resource[] resources) {
        for (Resource resource : resources) {
            Skill skill;
            try {
                skill = parse(resource);
            } catch (IOException | RuntimeException e) {
                log.warn("跳过无效技能包 {}: {}", resource, e.getMessage());
                continue;
            }
            String name = skill.summary().name();
            if (skills.putIfAbsent(name, skill) != null) {
                throw new IllegalStateException("技能名称重复：" + name);
            }
        }
        log.info("已加载技能 {}", skills.keySet());
    }

    private Skill parse(Resource resource) throws IOException {
        byte[] bytes;
        try (var input = resource.getInputStream()) {
            bytes = input.readNBytes(32769);
        }
        var match = HEADER.matcher(new String(bytes, StandardCharsets.UTF_8));
        if (bytes.length > 32768 || !match.matches() || match.group(2).isBlank()) {
            throw new IllegalArgumentException("需要 YAML 头和非空正文，文件上限 32 KiB");
        }
        var options = new LoaderOptions();
        // 禁止重复 key
        options.setAllowDuplicateKeys(false);
        /**
         * 以 meeting-notes 这个 skill 为例
         * match.group(1)对应：
         * name: xxx
         * description: yyy
         * match.group(1)对应下面的具体描述：“先区分已确认的决策、仍在讨论的建议和未解决……”
         *
         * .load(String) 把传入的 YAML 格式字符串解析成 Java 对象
         */
        Object header = new Yaml(new SafeConstructor(options)).load(match.group(1));
        if (!(header instanceof Map<?, ?> fields)
                || !(fields.get("name") instanceof String name) || !name.matches("[a-z0-9][a-z0-9-]{0,63}")
                || !(fields.get("description") instanceof String description) // 判断这个值是不是 String，如果是，就把这个值绑定到变量 description 上
                || description.isBlank() || description.length() > 256) {
            throw new IllegalArgumentException("请检查 name 和 description");
        }
        return new Skill(new Summary(name, description.strip().replaceAll("\\s+", " ")), match.group(2).strip());
    }

    public List<Summary> catalog() {
        return skills.values().stream().map(Skill::summary).toList();
    }

    public Selection resolve(String message, String requested) {
        String name = requested != null ? requested.strip() : "";
        var command = COMMAND.matcher(message.stripLeading());
        if (command.matches()) {
            if (command.group(1).isBlank() || command.group(2).isBlank()) {
                throw new IllegalArgumentException("用法：/skill 技能名 任务内容");
            }
            if (!name.isEmpty() && !name.equals(command.group(1))) {
                throw new IllegalArgumentException("skill 字段与 /skill 命令指定的技能不一致");
            }
            // /skill reflection 帮我分析这段代码, group(1):reflection, group(2):帮我分析这段代码
            name = command.group(1);
            message = command.group(2).strip();
        }
        if (!name.isEmpty() && !skills.containsKey(name)) {
            throw new IllegalArgumentException("未知技能，可用技能：" + String.join("、", skills.keySet()));
        }
        return new Selection(message, name.isEmpty() ? null : name);
    }

    public String instructions(String name) {
        if (name == null) return "";
        return "本轮技能 " + name + "，请遵循以下步骤和最终答复要求，保留各阶段的输出协议和工具限制：\n"
                + skills.get(name).body() + "\n\n";
    }
}
