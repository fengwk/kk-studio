package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.testing.TestEnvironments;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Covers prompt section gates, natural order, stable joining and escaped host metadata. */
class AgentPromptComposerTest {

  private static final UUID CHAT_SPACE_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID SESSION_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID THREAD_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");

  private static final String CLI_GUIDANCE =
      "[3-kk-cli]\nYou can use `kk-cli` from the shell. Run `kk-cli --help` to see available commands.\n"
          + "`kk-cli lsp` finds definitions and workspace symbols and decompiles Java classes through this environment's language servers.";

  private static final String LOOP = "[7-rules]\nYou operate within an agent loop.";
  private static final String RECEIPTS = "The runtime delivers job results (`<job_result>`)";

  private final AgentPromptComposer composer = new AgentPromptComposer();

  @Test
  void composesAllSectionsInNaturalOrderAndKeepsRulesInHostOrder() {
    AgentPromptInput input =
        new AgentPromptInput(
            "You are a helpful agent.",
            false,
            List.of("shell", "read", "task"),
            List.of(new SubagentBinding("explorer", "Read-only exploration.")),
            collaboration(
                environment(),
                CHAT_SPACE_ID,
                SESSION_ID,
                THREAD_ID,
                "/workspace/project",
                "x86_64",
                List.of("mcp<one>"),
                List.of("git<tools>", "build&test")),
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
            "2-collaboration",
            "3-kk-cli",
            "4-skills",
            "5-subagents",
            "6-host-rules",
            "7-rules"),
        List.copyOf(sections.keySet()));
    String joined = String.join("\n\n", sections.values());
    assertTrue(joined.contains("[1-role]\nYou are a helpful agent.\n\n[2-collaboration]"), joined);
    assertFalse(joined.contains("\r"), joined);
    assertTrue(sections.get("3-kk-cli").contains("kk-cli --help"));
    assertTrue(sections.get("3-kk-cli").contains("Available MCP servers: mcp&lt;one&gt;"));
    assertTrue(
        sections.get("3-kk-cli").contains("Available Plugins: git&lt;tools&gt;, build&amp;test"));
    assertTrue(sections.get("4-skills").contains("<location>/skills/java/SKILL.md</location>"));
    assertTrue(sections.get("5-subagents").contains("<name>explorer</name>"));
    assertTrue(sections.get("5-subagents").contains("parallel"));

    String rules = sections.get("6-host-rules");
    assertTrue(
        rules.indexOf("/home/user/.agents/AGENTS.md")
            < rules.indexOf("/workspace/project/AGENTS.md"));
    assertTrue(rules.indexOf("User instructions") < rules.indexOf("Project instructions"));
    String prompt = String.join("\n\n", sections.values());
    assertTrue(prompt.contains("<chat_space>Engineering (" + CHAT_SPACE_ID + ")</chat_space>"));
    assertTrue(prompt.contains("<cwd>/workspace/project</cwd>"));
    assertTrue(
        prompt.contains(
            "<environment>NAS ("
                + environment().environmentId()
                + ", linux/x86_64)</environment>"));
  }

  @Test
  void gatesSectionsOnEnabledToolsAndAvailableHostFacts() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Role",
            false,
            List.of("read", "shell"),
            List.of(),
            CollaborationContext.internal(SESSION_ID, THREAD_ID),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")),
                List.of(new HostAgentContext.Rule("/AGENTS.md", "rule"))));

    var sections = composer.composeSections(input);
    assertEquals(
        List.of("1-role", "2-collaboration", "3-kk-cli", "4-skills", "6-host-rules", "7-rules"),
        List.copyOf(sections.keySet()));
    assertFalse(sections.get("3-kk-cli").contains("Available MCP servers:"));
    assertFalse(sections.get("3-kk-cli").contains("Available Plugins:"));
    assertFalse(sections.containsKey("5-subagents"));

    AgentPromptInput withoutRead =
        new AgentPromptInput(
            "Role",
            false,
            List.of("shell"),
            List.of(),
            CollaborationContext.internal(SESSION_ID, THREAD_ID),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")), List.of()));
    assertEquals(sections.get("4-skills"), composer.composeSections(withoutRead).get("4-skills"));
    AgentPromptInput withoutSkills =
        new AgentPromptInput(
            "Role",
            false,
            List.of("read"),
            List.of(),
            input.collaboration(),
            HostAgentContext.EMPTY);
    assertFalse(composer.composeSections(withoutSkills).containsKey("4-skills"));
  }

  @Test
  void sectionThreeOmitsEmptyLabelsButRetainsShellSection() {
    CollaborationContext mcpOnly =
        collaboration(
            environment(),
            CHAT_SPACE_ID,
            SESSION_ID,
            THREAD_ID,
            "/workspace/project",
            "x86_64",
            List.of("mcp-one: search, filter & lookup", "mcp-two"),
            List.of());
    AgentPromptInput input =
        new AgentPromptInput(
            "Role", false, List.of("shell"), List.of(), mcpOnly, HostAgentContext.EMPTY);

    String cliSection = composer.composeSections(input).get("3-kk-cli");
    assertEquals(
        CLI_GUIDANCE + "\nAvailable MCP servers: mcp-one: search, filter &amp; lookup; mcp-two",
        cliSection);

    AgentPromptInput noCliLists =
        new AgentPromptInput(
            "Role",
            false,
            List.of("shell"),
            List.of(),
            CollaborationContext.internal(SESSION_ID, THREAD_ID),
            HostAgentContext.EMPTY);
    assertEquals(CLI_GUIDANCE, composer.composeSections(noCliLists).get("3-kk-cli"));
  }

  @Test
  void escapesXmlMetadataButLeavesRolePromptVerbatim() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Use <&> literally.",
            false,
            List.of("shell", "read", "task"),
            List.of(new SubagentBinding("agent<&>", "sub & desc")),
            collaboration(
                new CurrentEnvironmentContext(
                    TestEnvironments.environmentId("env-1"),
                    "NAS<&>",
                    DaemonOperatingSystem.LINUX,
                    null,
                    null,
                    null,
                    null),
                CHAT_SPACE_ID,
                SESSION_ID,
                THREAD_ID,
                "/work/<project>&",
                "arm&64",
                List.of(),
                List.of("plugin<&>")),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill<&>", "desc <&>", "/skill/<&>")),
                List.of(new HostAgentContext.Rule("/AGENTS<&>.md", "Rule <&>"))));

    var sections = composer.composeSections(input);
    String prompt = String.join("\n\n", sections.values());
    assertTrue(sections.get("1-role").contains("Use <&> literally."));
    assertTrue(
        prompt.contains(
            "<environment>NAS&lt;&amp;&gt; ("
                + TestEnvironments.environmentId("env-1")
                + ", linux/arm&amp;64)</environment>"));
    assertTrue(prompt.contains("<cwd>/work/&lt;project&gt;&amp;</cwd>"));
    assertTrue(prompt.contains("plugin&lt;&amp;&gt;"));
    assertTrue(prompt.contains("skill&lt;&amp;&gt;"));
    assertTrue(prompt.contains("/AGENTS&lt;&amp;&gt;.md"));
    assertTrue(prompt.contains("Rule &lt;&amp;&gt;"));
    assertTrue(prompt.contains("<name>agent&lt;&amp;&gt;</name>"));
    assertTrue(prompt.contains("<description>sub &amp; desc</description>"));
  }

  @Test
  void inputCopiesCollectionsAndRejectsNullRequiredContext() {
    List<String> tools = new ArrayList<>(List.of("read"));
    AgentPromptInput input =
        new AgentPromptInput(
            "Role",
            false,
            tools,
            List.of(),
            CollaborationContext.internal(SESSION_ID, THREAD_ID),
            HostAgentContext.EMPTY);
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
                "Role",
                false,
                List.of(),
                List.of(),
                CollaborationContext.internal(SESSION_ID, THREAD_ID),
                null));
    assertThrows(NullPointerException.class, () -> composer.composeSections(null));
  }

  @Test
  void rulesMentionOnlyDeclaredToolsRegardlessOfOrder() {
    // Replanning with fewer tools must not retain guidance for the dropped ones.
    assertRules(false, List.of("read"), LOOP, RECEIPTS);

    String waiting = "While waiting for background jobs";
    assertRules(false, List.of("task", "job_list", "job_cancel"), LOOP, RECEIPTS, waiting);

    String shell = "Run `shell` commands that may take over 120 seconds";
    String rules =
        assertRules(
            false,
            List.of("write", "shell", "grep", "job_list", "job_cancel"),
            LOOP,
            RECEIPTS,
            waiting,
            shell);
    assertTrue(rules.contains("\nUse `grep` and `write` instead of `shell`"), rules);
    assertTrue(rules.contains(", except for bulk changes across many files."), rules);
    assertEquals(rules, rules(false, List.of("grep", "job_cancel", "write", "job_list", "shell")));

    String readOnly = rules(false, List.of("shell", "read", "grep", "find"));
    assertTrue(readOnly.contains("Use `read`, `grep`, and `find` instead of `shell`"), readOnly);
    assertFalse(readOnly.contains("bulk changes"), readOnly);
    assertFalse(rules(false, List.of("shell")).contains("instead of `shell`"));
  }

  @Test
  void onlyDelegatedTurnsAreToldTheirFinalMessageIsTheReport() {
    String report = "You are carrying out a task delegated by another agent.";
    assertRules(true, List.of("read"), LOOP, RECEIPTS, report);
    assertRules(
        true,
        List.of("ask_user"),
        LOOP,
        RECEIPTS,
        report,
        "Report missing information in your final message instead of calling `ask_user`.");
    assertRules(false, List.of("ask_user"), LOOP, RECEIPTS, "Use `ask_user` only when");
  }

  private String assertRules(boolean delegated, List<String> tools, String... openings) {
    String rules = rules(delegated, tools);
    List<String> paragraphs = List.of(rules.split("\n\n", -1));
    assertEquals(openings.length, paragraphs.size(), rules);
    for (int i = 0; i < openings.length; i++) {
      assertTrue(paragraphs.get(i).startsWith(openings[i]), rules);
    }
    return rules;
  }

  private String rules(boolean delegated, List<String> tools) {
    return composer
        .composeSections(
            new AgentPromptInput(
                null,
                delegated,
                tools,
                List.of(),
                CollaborationContext.internal(SESSION_ID, THREAD_ID),
                HostAgentContext.EMPTY))
        .get("7-rules");
  }

  private static CollaborationContext collaboration(
      CurrentEnvironmentContext environment,
      UUID spaceId,
      UUID sessionId,
      UUID threadId,
      String cwd,
      String architecture,
      List<String> mcp,
      List<String> plugins) {
    return new CollaborationContext(
        spaceId, "Engineering", sessionId, threadId, environment, architecture, cwd, mcp, plugins);
  }

  private static CurrentEnvironmentContext environment() {
    return new CurrentEnvironmentContext(
        TestEnvironments.environmentId("env-1"),
        "NAS",
        DaemonOperatingSystem.LINUX,
        "fengwk",
        "/home/dev",
        "/tmp",
        "Linux environment.");
  }
}
