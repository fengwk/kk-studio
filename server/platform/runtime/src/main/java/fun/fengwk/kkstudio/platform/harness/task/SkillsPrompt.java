package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects host-discovered skills into stable prompt sections for Builtin and Local turns. */
final class SkillsPrompt {
  private static final String SYSTEM = "fun/fengwk/kkstudio/harness/prompts/system/";
  private static final String LOCAL =
      "fun/fengwk/kkstudio/harness/prompts/local/external-skills.md";

  private SkillsPrompt() {}

  static String builtin(List<HostAgentContext.Skill> skills) {
    return skills.isEmpty() ? "" : render(SYSTEM + "4-skills.md", skills);
  }

  static String local(List<HostAgentContext.Skill> skills) {
    return skills.isEmpty() ? "" : render(LOCAL, skills);
  }

  private static String render(String template, List<HostAgentContext.Skill> skills) {
    return PromptRenderer.render(template, Map.of("skills", entries(skills))).stripTrailing();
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
