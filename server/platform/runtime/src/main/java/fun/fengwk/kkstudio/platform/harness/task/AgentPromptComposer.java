package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCallOperations;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Composes BuiltinAgent system prompt sections from the final tool declarations and turn facts. */
@Component
public final class AgentPromptComposer {

  private static final String SYSTEM = "fun/fengwk/kkstudio/harness/prompts/system/";
  private static final String PLATFORM_SYSTEM = "fun/fengwk/kkstudio/platform/prompts/system/";
  private static final List<String> FILE_TOOLS =
      List.of(
          BuiltinTools.READ,
          BuiltinTools.GREP,
          BuiltinTools.FIND,
          BuiltinTools.EDIT,
          BuiltinTools.WRITE);

  /** The section keys sort naturally in the same order as the persisted prompt sections. */
  public Map<String, String> composeSections(AgentPromptInput input) {
    Objects.requireNonNull(input, "input");
    Set<String> tools = Set.copyOf(input.toolNames());
    Map<String, String> sections = new TreeMap<>();

    if (hasText(input.agentInstructions())) {
      sections.put(SystemSection.ROLE.key(), input.agentInstructions());
    }

    String cli =
        tools.contains(BuiltinTools.SHELL)
                && input.collaboration().environment().environmentId() != null
            ? cliGuidance(input.cliPermissions())
            : "";
    sections.put(
        SystemSection.HARNESS.key(),
        render(PLATFORM_SYSTEM + "2-harness.md", Map.of("cli", cli.isEmpty() ? false : cli)));

    if (!input.hostContext().skills().isEmpty()) {
      sections.put(SystemSection.SKILLS.key(), SkillsPrompt.render(input.hostContext().skills()));
    }

    if (tools.contains(BuiltinTools.TASK) && !input.subagents().isEmpty()) {
      List<Map<String, String>> subagents =
          input.subagents().stream()
              .map(
                  subagent ->
                      Map.of("name", subagent.name(), "description", subagent.description()))
              .toList();
      sections.put(
          SystemSection.SUBAGENTS.key(),
          render(SYSTEM + "5-subagents.md", Map.of("subagents", subagents)));
    }

    if (!input.hostContext().rules().isEmpty()) {
      List<Map<String, String>> rules =
          input.hostContext().rules().stream()
              .map(rule -> Map.of("path", rule.path(), "content", rule.content()))
              .toList();
      sections.put(
          SystemSection.HOST_RULES.key(),
          render(SYSTEM + "6-host-rules.md", Map.of("rules", rules)));
    }
    sections.put(SystemSection.RULES.key(), rules(tools, input.delegated()));
    String environment = environment(input.collaboration());
    if (!environment.isEmpty()) {
      sections.put(SystemSection.ENVIRONMENT.key(), environment);
    }
    return Collections.unmodifiableMap(sections);
  }

  static String cliGuidance(List<String> permissions) {
    if (permissions.isEmpty()) {
      return "";
    }
    var available =
        ExecutionCallOperations.publicOperations().stream()
            .filter(
                op ->
                    ExecutionCallOperations.requiredPermissions(op)
                        .filter(permissions::containsAll)
                        .isPresent())
            .toList();
    if (available.isEmpty()) {
      return "";
    }
    return available.contains("skill.list")
        ? render(PLATFORM_SYSTEM + "cli.md", Map.of())
        : "Run `kk-cli --help` for commands. See `$KK_CLI_SKILL` for guidance.";
  }

  static String environment(CollaborationContext context) {
    return context.hasFacts() ? render(PLATFORM_SYSTEM + "8-environment.md", context.values()) : "";
  }

  private static String rules(Set<String> tools, boolean delegated) {
    List<String> fileTools =
        FILE_TOOLS.stream().filter(tools::contains).map(name -> "`" + name + "`").toList();
    return render(
        SYSTEM + "7-rules.md",
        Map.of(
            "delegated",
            delegated,
            // The job tools are declared exactly when a declared tool can start background jobs.
            "jobs",
            tools.contains(BuiltinTools.JOB_LIST),
            "shell",
            tools.contains(BuiltinTools.SHELL),
            "fileTools",
            fileTools.isEmpty() ? false : englishList(fileTools),
            "bulkChanges",
            tools.contains(BuiltinTools.EDIT) || tools.contains(BuiltinTools.WRITE),
            "editAndWrite",
            tools.contains(BuiltinTools.EDIT) && tools.contains(BuiltinTools.WRITE),
            "askUser",
            tools.contains(BuiltinTools.ASK_USER)));
  }

  private static String englishList(List<String> items) {
    if (items.size() <= 2) {
      return String.join(" and ", items);
    }
    return String.join(", ", items.subList(0, items.size() - 1)) + ", and " + items.getLast();
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private static String render(String resource, Map<String, ?> values) {
    return PromptRenderer.render(resource, values).stripTrailing();
  }
}
