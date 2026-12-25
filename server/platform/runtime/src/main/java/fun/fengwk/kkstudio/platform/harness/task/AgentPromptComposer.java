package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Composes the six stable, capability-driven BuiltinAgent system prompt sections. */
@Component
public final class AgentPromptComposer {

  private static final String SYSTEM = "fun/fengwk/kkstudio/harness/prompts/system/";

  /** The section keys sort naturally in the same order as the persisted prompt sections. */
  public Map<String, String> composeSections(AgentPromptInput input) {
    Objects.requireNonNull(input, "input");
    Set<String> tools = Set.copyOf(input.toolNames());
    Map<String, String> sections = new TreeMap<>();

    if (hasText(input.agentInstructions())) {
      sections.put(
          SystemSection.ROLE.key(), render("1-role.md", Map.of("role", input.agentInstructions())));
    }

    Map<String, Object> collaboration = input.collaboration().values();
    if (collaboration.values().stream().anyMatch(value -> !Boolean.FALSE.equals(value))) {
      sections.put(SystemSection.COLLABORATION.key(), render("2-collaboration.md", collaboration));
    }

    if (tools.contains(BuiltinTools.SHELL)) {
      sections.put(
          SystemSection.CLI.key(), render("3-kk-cli.md", input.collaboration().cliValues()));
    }

    if (tools.contains(BuiltinTools.READ) && !input.hostContext().skills().isEmpty()) {
      sections.put(SystemSection.SKILLS.key(), SkillsPrompt.builtin(input.hostContext().skills()));
    }

    if (tools.contains(BuiltinTools.TASK) && !input.subagents().isEmpty()) {
      List<Map<String, String>> subagents =
          input.subagents().stream()
              .map(
                  subagent ->
                      Map.of("name", subagent.name(), "description", subagent.description()))
              .toList();
      sections.put(
          SystemSection.SUBAGENTS.key(), render("5-subagents.md", Map.of("subagents", subagents)));
    }

    if (!input.hostContext().rules().isEmpty()) {
      List<Map<String, String>> rules =
          input.hostContext().rules().stream()
              .map(rule -> Map.of("path", rule.path(), "content", rule.content()))
              .toList();
      sections.put(
          SystemSection.HOST_RULES.key(), render("6-host-rules.md", Map.of("rules", rules)));
    }
    for (String name : sections.keySet()) {
      if (SystemSection.find(name) == null) {
        throw new IllegalStateException("System section must declare its source owner: " + name);
      }
    }
    return Collections.unmodifiableMap(sections);
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private static String render(String template, Map<String, ?> values) {
    return PromptRenderer.render(SYSTEM + template, values).stripTrailing();
  }
}
