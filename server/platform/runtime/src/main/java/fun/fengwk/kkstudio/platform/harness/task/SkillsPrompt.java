package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects host-discovered skills into stable prompt sections for Builtin and Local turns. */
final class SkillsPrompt {
  private static final String TEMPLATE = "fun/fengwk/kkstudio/harness/prompts/system/4-skills.md";

  private SkillsPrompt() {}

  static String render(List<HostAgentContext.Skill> skills) {
    return skills.isEmpty()
        ? ""
        : PromptRenderer.render(TEMPLATE, Map.of("skills", entries(skills))).stripTrailing();
  }

  private static List<Map<String, String>> entries(List<HostAgentContext.Skill> skills) {
    return skills.stream()
        .map(
            skill -> {
              Map<String, String> entry = new LinkedHashMap<>();
              entry.put("name", skill.name());
              entry.put("description", skill.description());
              entry.put("path", skill.path());
              return entry;
            })
        .toList();
  }
}
