package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 受版本控制的内置Skill清单；仅按选定ID加载正文，不执行文件中的代码或动态路径。 */
@Component
public class SkillCatalog {
    private final List<Manifest> manifests;

    public SkillCatalog(ObjectMapper json) throws IOException {
        try (var input = new ClassPathResource("skills/catalog.json").getInputStream()) {
            manifests = List.of(json.readValue(input, Manifest[].class));
        }
        if (!manifests.stream()
                        .map(Manifest::id)
                        .collect(java.util.stream.Collectors.toSet())
                        .equals(Set.of("rail", "flight", "hotel", "map"))
                || manifests.size() != 4)
            throw new IllegalStateException("Invalid built-in skill catalog");
    }

    public List<Manifest> manifests() {
        return manifests;
    }

    /** 返回内置清单；未知ID统一404，不能用ID构造任意文件路径。 */
    public Manifest manifest(String id) {
        return manifests.stream()
                .filter(item -> item.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND", "Skill不存在"));
    }

    /** 正文仅在调用方完成能力授权后加载；返回文本供任务使用，不解释为宿主操作权限。 */
    public String instructions(String id) {
        manifest(id);
        try (var input = new ClassPathResource("skills/" + id + ".md").getInputStream()) {
            byte[] bytes = input.readNBytes(8193);
            require(bytes.length <= 8192, 500, "SKILL_CONFIGURATION", "Skill正文超限");
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load built-in skill", failure);
        }
    }

    public record Manifest(
            String id,
            String name,
            String version,
            String purpose,
            List<String> tools,
            String input,
            String output,
            String scope) {}

    public record LoadedSkill(Manifest manifest, String instructions) {}
}
