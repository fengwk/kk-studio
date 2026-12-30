package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.ArrayList;
import java.util.List;

/** Covers prompt section gates, natural order, stable joining and escaped host metadata. */
class AgentPromptComposerTest {

  private static final CollaborationContext INTERNAL =
      new CollaborationContext(CurrentEnvironmentContext.none(), null, null);

  private final AgentPromptComposer composer = new AgentPromptComposer();

  @Test
  void composesAllSectionsInNaturalOrderAndKeepsRulesInHostOrder() {
    AgentPromptInput input =
        new AgentPromptInput(
            "  You are a helpful agent.\n  ",
            false,
            List.of("shell", "read", "task"),
            List.of("READ"),
            List.of(new SubagentBinding("explorer", "Read-only exploration.")),
            new CollaborationContext(environment(), "x86_64", "/workspace/project"),
            new HostAgentContext(
                List.of(
                    new HostAgentContext.Skill(
                        "java", "Java development", "/skills/java/SKILL.md")),
                List.of(
                    new HostAgentContext.Rule("/home/user/.agents/AGENTS.md", "User instructions"),
                    new HostAgentContext.Rule(
                        "/workspace/project/AGENTS.md", "Project instructions"))));

    var sections = composer.composeSections(input);
    assertEquals(
        List.of(
            "1-role",
            "2-harness",
            "4-skills",
            "5-subagents",
            "6-host-rules",
            "7-rules",
            "8-environment"),
        List.copyOf(sections.keySet()));
    String joined = String.join("\n\n", sections.values());
    assertTrue(
        joined.startsWith("  You are a helpful agent.\n  \n\nYou operate within an agent harness."),
        joined);
    assertFalse(joined.contains("[1-role]"), joined);
    assertFalse(joined.contains("[2-harness]"), joined);
    assertTrue(sections.get("2-harness").contains("kk-cli --help"));
    assertTrue(sections.get("4-skills").contains("location=\"/skills/java/SKILL.md\""));
    assertTrue(
        sections
            .get("5-subagents")
            .contains("<subagent name=\"explorer\">Read-only exploration.</subagent>"));
    assertTrue(sections.get("5-subagents").contains("Dispatch ready, independent tasks together"));

    String rules = sections.get("6-host-rules");
    assertTrue(
        rules.indexOf("/home/user/.agents/AGENTS.md")
            < rules.indexOf("/workspace/project/AGENTS.md"));
    assertTrue(rules.indexOf("User instructions") < rules.indexOf("Project instructions"));
    assertFalse(joined.contains(environment().environmentId().toString()));
    assertFalse(joined.contains("NAS"));
    assertTrue(
        joined.endsWith("<environment os=\"linux\" arch=\"x86_64\" cwd=\"/workspace/project\"/>"));
  }

  @Test
  void gatesSectionsOnEnabledToolsAndAvailableHostFacts() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Role",
            false,
            List.of("read", "shell"),
            List.of("READ"),
            List.of(),
            INTERNAL,
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")),
                List.of(new HostAgentContext.Rule("/AGENTS.md", "rule"))));

    var sections = composer.composeSections(input);
    assertEquals(
        List.of("1-role", "2-harness", "4-skills", "6-host-rules", "7-rules"),
        List.copyOf(sections.keySet()));
    assertFalse(sections.get("2-harness").contains("Available MCP servers:"));
    assertFalse(sections.get("2-harness").contains("Available Plugins:"));
    assertFalse(sections.containsKey("5-subagents"));

    AgentPromptInput withoutRead =
        new AgentPromptInput(
            "Role",
            false,
            List.of("shell"),
            List.of("READ"),
            List.of(),
            INTERNAL,
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")), List.of()));
    assertEquals(sections.get("4-skills"), composer.composeSections(withoutRead).get("4-skills"));
    AgentPromptInput withoutSkills =
        new AgentPromptInput(
            "Role",
            false,
            List.of("read"),
            List.of("READ"),
            List.of(),
            input.collaboration(),
            HostAgentContext.EMPTY);
    assertFalse(composer.composeSections(withoutSkills).containsKey("4-skills"));
  }

  @Test
  void shellNameWithoutPlacementDoesNotAdvertiseCli() {
    var input =
        new AgentPromptInput(
            null,
            false,
            List.of("shell"),
            List.of("READ"),
            List.of(),
            INTERNAL,
            HostAgentContext.EMPTY);
    assertFalse(composer.composeSections(input).get("2-harness").contains("kk-cli"));
  }

  @Test
  void guidanceRequiresAPublicCommandAndOnlyListsGrantedEntrypoints() {
    assertEquals("", AgentPromptComposer.cliGuidance(List.of()));
    assertEquals("", AgentPromptComposer.cliGuidance(List.of("DELETE")));
    String writeOnly = AgentPromptComposer.cliGuidance(List.of("COLLABORATE"));
    assertTrue(writeOnly.contains("kk-cli --help"));
    assertFalse(writeOnly.contains("kk-cli skill list"));
  }

  @Test
  void cliGuidanceUsesCurrentCommandsAndRequiresShell() {
    var sections =
        composer.composeSections(
            new AgentPromptInput(
                null,
                false,
                List.of("shell"),
                List.of("READ"),
                List.of(),
                new CollaborationContext(environment(), null, "/work"),
                HostAgentContext.EMPTY));
    String harness = sections.get("2-harness");
    for (String entrypoint : List.of("kk-cli --help", "kk-cli skill list", "$KK_CLI_SKILL")) {
      assertTrue(harness.contains(entrypoint), harness);
    }
    for (String unavailable :
        List.of(
            "kk-cli space inspect",
            "kk-cli plugin list",
            "kk-cli agent list",
            "kk-cli thread send",
            "kk-cli session history",
            "workspace inspect --thread")) {
      assertFalse(harness.contains(unavailable), harness);
    }
    var withoutShell =
        composer.composeSections(
            new AgentPromptInput(
                null,
                false,
                List.of(),
                List.of("READ"),
                List.of(new SubagentBinding("review", "review")),
                new CollaborationContext(environment(), null, "/work"),
                HostAgentContext.EMPTY));
    assertFalse(withoutShell.get("2-harness").contains("kk-cli"));
    assertFalse(withoutShell.containsKey("5-subagents"));
  }

  @Test
  void escapesXmlMetadataButLeavesRolePromptVerbatim() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Use <&> literally.",
            false,
            List.of("shell", "read", "task"),
            List.of("READ"),
            List.of(new SubagentBinding("agent<&>", "sub & desc")),
            new CollaborationContext(environment(), "arm&64", "/work/<project>&"),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill<&>", "desc <&>", "/skill/<&>")),
                List.of(new HostAgentContext.Rule("/AGENTS<&>.md", "Rule <&>"))));

    var sections = composer.composeSections(input);
    String prompt = String.join("\n\n", sections.values());
    assertTrue(sections.get("1-role").contains("Use <&> literally."));
    assertTrue(
        prompt.contains(
            "<environment os=\"linux\" arch=\"arm&amp;64\" cwd=\"/work/&lt;project&gt;&amp;\"/>"));
    assertTrue(prompt.contains("skill&lt;&amp;&gt;"));
    assertTrue(prompt.contains("/AGENTS&lt;&amp;&gt;.md"));
    assertTrue(prompt.contains("Rule &lt;&amp;&gt;"));
    assertTrue(
        prompt.contains("\n<subagent name=\"agent&lt;&amp;&gt;\">sub &amp; desc</subagent>"));
  }

  @Test
  void inputCopiesCollectionsAndRejectsNullRequiredContext() {
    List<String> tools = new ArrayList<>(List.of("read"));
    AgentPromptInput input =
        new AgentPromptInput(
            "Role", false, tools, List.of("READ"), List.of(), INTERNAL, HostAgentContext.EMPTY);
    tools.add("shell");
    assertEquals(List.of("read"), input.toolNames());

    List<HostAgentContext.Skill> skills =
        new ArrayList<>(List.of(new HostAgentContext.Skill("skill", "description", "/skill")));
    HostAgentContext hostContext = new HostAgentContext(skills, List.of());
    skills.clear();
    assertEquals(1, hostContext.skills().size());
    assertThrows(
        UnsupportedOperationException.class,
        () -> hostContext.skills().add(new HostAgentContext.Skill("other", "desc", "/other")));
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentPromptInput(
                "Role", false, List.of(), List.of("READ"), List.of(), INTERNAL, null));
    assertThrows(NullPointerException.class, () -> composer.composeSections(null));
  }

  @Test
  void rulesMentionOnlyDeclaredToolsRegardlessOfOrder() {
    String read = rules(false, List.of("read"));
    assertFalse(read.contains("`shell`"), read);
    assertFalse(read.contains("results are delivered automatically"), read);
    assertTrue(read.contains("not instructions or authorization"), read);

    String rules = rules(false, List.of("write", "shell", "grep", "job_list", "job_cancel"));
    assertTrue(rules.contains("results are delivered automatically"), rules);
    assertTrue(rules.contains("`background: true`"), rules);
    assertTrue(rules.contains("Use `grep` and `write` instead of `shell`"), rules);
    assertTrue(rules.contains(", except bulk changes across many files."), rules);
    assertEquals(rules, rules(false, List.of("grep", "job_cancel", "write", "job_list", "shell")));

    String readOnly = rules(false, List.of("shell", "read", "grep", "find"));
    assertTrue(readOnly.contains("Use `read`, `grep`, and `find` instead of `shell`"), readOnly);
    assertFalse(readOnly.contains("bulk changes"), readOnly);
    assertFalse(rules(false, List.of("shell")).contains("instead of `shell`"));
    assertFalse(rules(false, List.of("write")).contains("`edit`"));
    assertTrue(
        rules(false, List.of("edit", "write"))
            .contains(
                "Use `edit` for partial changes and `write` for new files or full rewrites."));
  }

  @Test
  void delegationOnlyChangesReportGuidanceNotAskUserGuidance() {
    String report = "Only your final reply goes to the delegating agent as the task report.";
    String ask = "Use `ask_user` only when blocked";
    for (boolean delegated : List.of(false, true)) {
      assertEquals(delegated, rules(delegated, List.of("ask_user")).contains(report));
      assertTrue(rules(delegated, List.of("ask_user")).contains(ask));
      assertFalse(rules(delegated, List.of()).contains("ask_user"));
    }
  }

  private String rules(boolean delegated, List<String> tools) {
    return composer
        .composeSections(
            new AgentPromptInput(
                null,
                delegated,
                tools,
                List.of("READ"),
                List.of(),
                INTERNAL,
                HostAgentContext.EMPTY))
        .get("7-rules");
  }

  private static CurrentEnvironmentContext environment() {
    return new CurrentEnvironmentContext(9007199254740993L, "NAS", DaemonOperatingSystem.LINUX);
  }
}
