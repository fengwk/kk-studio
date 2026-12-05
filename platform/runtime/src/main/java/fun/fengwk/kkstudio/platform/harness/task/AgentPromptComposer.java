package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.Collections;
import java.util.LinkedHashMap;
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
      sections.put("1-role", render("1-role.md", Map.of("role", input.agentInstructions())));
    }

    Map<String, Object> collaboration = collaborationValues(input);
    if (collaboration.values().stream().anyMatch(value -> !Boolean.FALSE.equals(value))) {
      sections.put("2-collaboration", render("2-collaboration.md", collaboration));
    }

    if (tools.contains("shell")) {
      List<Map<String, String>> plugins =
          input.pluginNames().stream().map(name -> Map.of("name", name)).toList();
      sections.put("3-kk-cli", render("3-kk-cli.md", Map.of("plugins", plugins)));
    }

    if (tools.contains("read") && !input.hostContext().skills().isEmpty()) {
      List<Map<String, String>> skills =
          input.hostContext().skills().stream()
              .map(
                  skill ->
                      Map.of(
                          "name", skill.name(),
                          "description", skill.description(),
                          "path", skill.path()))
              .toList();
      sections.put("4-skills", render("4-skills.md", Map.of("skills", skills)));
    }

    if (tools.contains("task") && !input.subagents().isEmpty()) {
      List<Map<String, String>> subagents =
          input.subagents().stream()
              .map(
                  subagent ->
                      Map.of("name", subagent.name(), "description", subagent.description()))
              .toList();
      sections.put("5-subagents", render("5-subagents.md", Map.of("subagents", subagents)));
    }

    if (!input.hostContext().rules().isEmpty()) {
      List<Map<String, String>> rules =
          input.hostContext().rules().stream()
              .map(rule -> Map.of("path", rule.path(), "content", rule.content()))
              .toList();
      sections.put("6-host-rules", render("6-host-rules.md", Map.of("rules", rules)));
    }
    return Collections.unmodifiableMap(sections);
  }

  private static Map<String, Object> collaborationValues(AgentPromptInput input) {
    CurrentEnvironmentContext environment = input.currentEnvironment();
    Map<String, Object> values = new LinkedHashMap<>();
    put(values, "chatSpaceId", input.chatSpaceId());
    put(values, "sessionId", input.sessionId());
    put(values, "threadId", input.threadId());
    put(values, "cwd", input.cwd());
    put(values, "architecture", input.architecture());
    put(values, "environmentName", environment.environmentName());
    put(
        values,
        "operatingSystem",
        environment.environmentId() == null ? null : operatingSystem(environment));
    return values;
  }

  private static void put(Map<String, Object> values, String key, Object value) {
    values.put(key, value == null || value.toString().isBlank() ? false : value);
  }

  private static String operatingSystem(CurrentEnvironmentContext environment) {
    return environment.operatingSystem() == null
        ? "unknown"
        : environment.operatingSystem().wireValue();
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private static String render(String template, Map<String, ?> values) {
    return PromptRenderer.render(SYSTEM + template, values).stripTrailing();
  }
}
