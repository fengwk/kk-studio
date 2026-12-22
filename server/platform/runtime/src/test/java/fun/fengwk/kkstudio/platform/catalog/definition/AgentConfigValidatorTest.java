package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorDescriptor;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessContributor;
import fun.fengwk.kkstudio.harness.contributor.api.TestHarnessContributors;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolOutcome;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.TestRuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.harness.tool.BuiltinFileToolsTestSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Agent 配置的校验：工具名必须来自运行时目录的当前 epoch 且对应可选择条目，且 skill 名必须遵守有界长度规则。 */
class AgentConfigValidatorTest {

  private static final String CUSTOM_TOOL_NAME = "custom_tool";
  private static final String ENVIRONMENT_TOOL_NAME = "read";

  /** compact 是内置 INTERNAL 工具：task 已是可选工具，Agent 不能在配置阶段选择 compact。 */
  private static final String INTERNAL_TOOL_NAME = "compact";

  @Test
  void rejectsToolFromNonBuiltinContributor() {
    // Contributor tools are not part of a Builtin Agent's selectable capabilities.
    Tool fixedEnvironmentTool =
        tool(hostDescriptor(CUSTOM_TOOL_NAME), ToolRequirements.environment());
    try (Fixture fixture = new Fixture(List.of(hostTool("host_tool"), fixedEnvironmentTool))) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of(ENVIRONMENT_TOOL_NAME, "host_tool", CUSTOM_TOOL_NAME));
      config.setSkills(List.of("dev", "ops"));
      config.setSubagents(List.of("reviewer"));

      var error = assertThrows(DomainException.class, () -> fixture.validator.validate(config));
      assertTrue(error.getMessage().contains("tool is not builtin: host_tool"));
    }
  }

  @Test
  void acceptsGenericEnvironmentToolRequirements() {
    // environmentRequired 但无固定 Environment 的通用环境能力同样随时可配置。
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of(ENVIRONMENT_TOOL_NAME));
      config.setSkills(List.of());
      config.setSubagents(List.of());

      assertDoesNotThrow(() -> fixture.validator.validate(config));
    }
  }

  @Test
  void rejectsUnknownToolName() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of("missing_tool"));
      config.setSkills(List.of());
      config.setSubagents(List.of());
      assertTrue(
          assertThrows(DomainException.class, () -> fixture.validator.validate(config))
              .getMessage()
              .contains("unknown agent tool: missing_tool"));
    }
  }

  @Test
  void acceptsWellFormedSkillNamesWithoutCheckingHostExistence() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of());
      config.setSkills(List.of("host-managed-skill", "Git Helper", "Review_Skill", "制图"));
      config.setSubagents(List.of());
      assertDoesNotThrow(() -> fixture.validator.validate(config));
    }
  }

  @Test
  void rejectsSkillNamesExceeding128UnicodeCodePointsOrContainingControls() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of());
      config.setSkills(List.of("x".repeat(129)));
      config.setSubagents(List.of());
      assertTrue(
          assertThrows(DomainException.class, () -> fixture.validator.validate(config))
              .getMessage()
              .contains("canonical names"));

      for (String invalid : List.of("line\nbreak", "tab\tname", "cr\rname")) {
        AgentConfigDTO malformed = new AgentConfigDTO();
        malformed.setTools(List.of());
        malformed.setSkills(List.of(invalid));
        malformed.setSubagents(List.of());
        assertTrue(
            assertThrows(DomainException.class, () -> fixture.validator.validate(malformed))
                .getMessage()
                .contains("canonical names"));
      }
    }
  }

  @Test
  void accepts128UnicodeSkillNamesAndRejectsMoreThan128Names() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO boundary = new AgentConfigDTO();
      boundary.setTools(List.of());
      String unicode128 = "\uD83D\uDE00".repeat(128);
      boundary.setSkills(List.of(unicode128));
      boundary.setSubagents(List.of());
      assertDoesNotThrow(() -> fixture.validator.validate(boundary));

      AgentConfigDTO tooMany = new AgentConfigDTO();
      tooMany.setTools(List.of());
      List<String> names = new ArrayList<>();
      for (int index = 0; index < 129; index++) {
        names.add("skill-" + index);
      }
      tooMany.setSkills(names);
      tooMany.setSubagents(List.of());
      assertTrue(
          assertThrows(DomainException.class, () -> fixture.validator.validate(tooMany))
              .getMessage()
              .contains("at most 128"));
    }
  }

  @Test
  void rejectsDuplicateSkillNames() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of());
      config.setSkills(List.of("review", "review"));
      config.setSubagents(List.of());

      DomainException error =
          assertThrows(DomainException.class, () -> fixture.validator.validate(config));
      assertTrue(
          error.getMessage().contains("agent config skills must not contain duplicates: review"));
    }
  }

  @Test
  void rejectsInternalToolSelection() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of(INTERNAL_TOOL_NAME));
      config.setSkills(List.of());
      config.setSubagents(List.of());

      DomainException error =
          assertThrows(DomainException.class, () -> fixture.validator.validate(config));
      assertTrue(error.getMessage().contains("internal tool"));
    }
  }

  @Test
  void rejectsSubagentNameExceeding64Characters() {
    try (Fixture fixture = new Fixture(List.of())) {
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(List.of());
      config.setSkills(List.of());
      config.setSubagents(List.of("x".repeat(65)));

      assertTrue(
          assertThrows(DomainException.class, () -> fixture.validator.validate(config))
              .getMessage()
              .contains("subagent name must be <= 64 characters"));
    }
  }

  /** 测试意图：subagent 名与 Agent 名共用同一字符集与长度规则，目录校验器必须与配置 codec 给出同一结论（validation， 而非仅长度一条）。 */
  @Test
  void rejectsSubagentNamesOutsideTheSharedRule() {
    try (Fixture fixture = new Fixture(List.of())) {
      for (String name :
          List.of(" ", " agent", "agent ", "my:agent", "my/agent", "my@agent", "my\\agent")) {
        AgentConfigDTO config = new AgentConfigDTO();
        config.setTools(List.of());
        config.setSkills(List.of());
        config.setSubagents(List.of(name));
        assertEquals(
            DomainErrorCode.VALIDATION,
            assertThrows(DomainException.class, () -> fixture.validator.validate(config)).code(),
            name);
      }
    }
  }

  @Test
  void rejectsDuplicateHostToolRegistration() {
    // 两个不同 contributor 声明相同 model-visible name 会在统一 catalog 构造边界被拒绝。
    ToolDescriptor descriptor = hostDescriptor("dup");
    HarnessContributor first =
        TestHarnessContributors.of(
            new ContributorDescriptor(new ContributorId("first"), "First", "1", Set.of()),
            registrar ->
                registrar.registerTool("dup", tool(descriptor), ToolVisibility.SELECTABLE, 0));
    HarnessContributor second =
        TestHarnessContributors.of(
            new ContributorDescriptor(new ContributorId("second"), "Second", "1", Set.of()),
            registrar ->
                registrar.registerTool("dup", tool(descriptor), ToolVisibility.SELECTABLE, 0));
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class, () -> HarnessCatalog.from(List.of(first, second)));
    assertTrue(error.getMessage().contains("duplicate tool name"));
  }

  private static Tool hostTool(String name) {
    return tool(hostDescriptor(name));
  }

  private static ToolDescriptor hostDescriptor(String name) {
    return new ToolDescriptor(
        name,
        name + " tool",
        name,
        new InputSchema("", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(5));
  }

  private static Tool tool(ToolDescriptor descriptor) {
    return tool(descriptor, ToolRequirements.none());
  }

  private static Tool tool(ToolDescriptor descriptor, ToolRequirements requirements) {
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolRequirements requirements() {
        return requirements;
      }

      @Override
      public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress) {
        throw new UnsupportedOperationException();
      }
    };
  }

  private static final class Fixture implements AutoCloseable {
    private final HarnessCatalog catalog;
    private final AgentConfigValidator validator;

    private Fixture(List<Tool> tools) {
      List<HarnessContributor> contributors = new ArrayList<>();
      Tool dummyTask = mock(Tool.class);
      when(dummyTask.descriptor()).thenReturn(hostDescriptor("task"));
      when(dummyTask.requirements()).thenReturn(ToolRequirements.none());
      contributors.add(
          new BuiltinHarnessContributor(
              BuiltinFileToolsTestSupport.fileTools(),
              dummyTask,
              () -> {
                throw new UnsupportedOperationException("job execution not used in this fixture");
              }));

      if (!tools.isEmpty()) {
        contributors.add(
            TestHarnessContributors.of(
                new ContributorDescriptor(new ContributorId("test"), "Test", "1", Set.of()),
                registrar -> {
                  for (int i = 0; i < tools.size(); i++) {
                    Tool tool = tools.get(i);
                    registrar.registerTool(
                        "custom-tool" + (i == 0 ? "" : "-" + i),
                        tool,
                        ToolVisibility.SELECTABLE,
                        0);
                  }
                }));
      }
      this.catalog = HarnessCatalog.from(contributors);
      this.validator = new AgentConfigValidator(TestRuntimeToolCatalogSource.of(catalog));
    }

    @Override
    public void close() {}
  }
}
