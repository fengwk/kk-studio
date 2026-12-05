package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.testing.TestEnvironments;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Covers the six prompt section gates, natural order, stable joining and escaped host metadata. */
class AgentPromptComposerTest {

  private static final UUID CHAT_SPACE_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID SESSION_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID THREAD_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");

  private final AgentPromptComposer composer = new AgentPromptComposer();

  @Test
  void composesAllSixSectionsInNaturalOrderAndKeepsRulesInHostOrder() {
    AgentPromptInput input =
        new AgentPromptInput(
            "You are a helpful agent.",
            environment(),
            List.of("shell", "read", "task"),
            List.of(new SubagentBinding("explorer", "Read-only exploration.")),
            CHAT_SPACE_ID,
            SESSION_ID,
            THREAD_ID,
            "/workspace/project",
            "x86_64",
            List.of("git<tools>", "build&test"),
            new HostAgentContext(
                List.of(
                    new HostAgentContext.Skill(
                        "java", "Java development", "/skills/java/SKILL.md")),
                List.of(
                    new HostAgentContext.Rule("/home/user/.agents/AGENTS.md", "User instructions"),
                    new HostAgentContext.Rule(
                        "/workspace/project/AGENTS.md", "Project instructions")),
                List.of("missing")));

    var sections = composer.composeSections(input);
    assertEquals(
        List.of("1-role", "2-collaboration", "3-kk-cli", "4-skills", "5-subagents", "6-host-rules"),
        List.copyOf(sections.keySet()));
    String joined = String.join("\n\n", sections.values());
    assertTrue(joined.contains("[1-role]\nYou are a helpful agent.\n\n[2-collaboration]"), joined);
    assertFalse(joined.contains("\r"), joined);
    assertTrue(sections.get("3-kk-cli").contains("kk-cli --help"));
    assertTrue(sections.get("3-kk-cli").contains("git&lt;tools&gt;"));
    assertTrue(sections.get("4-skills").contains("<location>/skills/java/SKILL.md</location>"));
    assertTrue(sections.get("5-subagents").contains("<name>explorer</name>"));
    assertTrue(sections.get("5-subagents").contains("parallel"));

    String rules = sections.get("6-host-rules");
    assertTrue(
        rules.indexOf("/home/user/.agents/AGENTS.md")
            < rules.indexOf("/workspace/project/AGENTS.md"));
    assertTrue(rules.indexOf("User instructions") < rules.indexOf("Project instructions"));
    String prompt = String.join("\n\n", sections.values());
    assertTrue(prompt.contains("<chat_space>" + CHAT_SPACE_ID + "</chat_space>"));
    assertTrue(prompt.contains("<cwd>/workspace/project</cwd>"));
    assertTrue(prompt.contains("<environment>NAS</environment>"));
  }

  @Test
  void gatesSectionsOnEnabledToolsAndAvailableHostFacts() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Role",
            none(),
            List.of("read", "shell"),
            List.of(),
            null,
            null,
            null,
            null,
            null,
            List.of(),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")),
                List.of(new HostAgentContext.Rule("/AGENTS.md", "rule")),
                List.of()));

    var sections = composer.composeSections(input);
    assertEquals(
        List.of("1-role", "3-kk-cli", "4-skills", "6-host-rules"), List.copyOf(sections.keySet()));
    assertFalse(sections.containsKey("2-collaboration"));
    assertFalse(sections.containsKey("5-subagents"));

    AgentPromptInput withoutRead =
        new AgentPromptInput(
            "Role",
            none(),
            List.of("shell"),
            List.of(),
            null,
            null,
            null,
            null,
            null,
            List.of(),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill", "description", "/skill")),
                List.of(),
                List.of()));
    assertFalse(composer.composeSections(withoutRead).containsKey("4-skills"));
  }

  @Test
  void escapesXmlMetadataButLeavesRolePromptVerbatim() {
    AgentPromptInput input =
        new AgentPromptInput(
            "Use <&> literally.",
            new CurrentEnvironmentContext(
                TestEnvironments.environmentId("env-1"),
                "NAS<&>",
                DaemonOperatingSystem.LINUX,
                null,
                null,
                null,
                null),
            List.of("shell", "read", "task"),
            List.of(new SubagentBinding("agent<&>", "sub & desc")),
            CHAT_SPACE_ID,
            null,
            null,
            "/work/<project>&",
            "arm&64",
            List.of("plugin<&>"),
            new HostAgentContext(
                List.of(new HostAgentContext.Skill("skill<&>", "desc <&>", "/skill/<&>")),
                List.of(new HostAgentContext.Rule("/AGENTS<&>.md", "Rule <&>")),
                List.of()));

    var sections = composer.composeSections(input);
    String prompt = String.join("\n\n", sections.values());
    assertTrue(sections.get("1-role").contains("Use <&> literally."));
    assertTrue(prompt.contains("<environment>NAS&lt;&amp;&gt;</environment>"));
    assertTrue(prompt.contains("<cwd>/work/&lt;project&gt;&amp;</cwd>"));
    assertTrue(prompt.contains("<architecture>arm&amp;64</architecture>"));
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
            none(),
            tools,
            List.of(),
            null,
            null,
            null,
            null,
            null,
            List.of(),
            HostAgentContext.EMPTY);
    tools.add("shell");
    assertEquals(List.of("read"), input.toolNames());

    List<HostAgentContext.Skill> skills =
        new ArrayList<>(List.of(new HostAgentContext.Skill("skill", "description", "/skill")));
    HostAgentContext hostContext = new HostAgentContext(skills, List.of(), List.of());
    skills.clear();
    assertEquals(1, hostContext.skills().size());
    assertThrows(
        UnsupportedOperationException.class,
        () -> hostContext.skills().add(new HostAgentContext.Skill("other", "desc", "/other")));
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentPromptInput(
                "Role", none(), List.of(), List.of(), null, null, null, null, null, List.of(),
                null));
    assertThrows(NullPointerException.class, () -> composer.composeSections(null));
  }

  private static CurrentEnvironmentContext none() {
    return CurrentEnvironmentContext.none();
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
