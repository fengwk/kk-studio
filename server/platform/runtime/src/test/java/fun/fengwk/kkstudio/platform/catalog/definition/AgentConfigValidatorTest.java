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
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.platform.harness.tool.BuiltinFileToolsTestSupport;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Agent 配置的校验：工具名语法、存在性与可见性、去重以及 subagent 共享规则。 */
class AgentConfigValidatorTest {

  private static final String ENVIRONMENT_TOOL_NAME = "read";

  /** job_list 是内置 INTERNAL 工具：task 已是可选工具，Agent 不能在配置阶段选择 job_list。 */
  private static final String INTERNAL_TOOL_NAME = "job_list";

  private final AgentConfigValidator validator = new AgentConfigValidator(catalog());

  @Test
  void acceptsSelectableBuiltinTools() {
    assertDoesNotThrow(
        () -> validator.validate(List.of(ENVIRONMENT_TOOL_NAME, "task"), List.of("reviewer")));
  }

  @Test
  void rejectsUnknownToolName() {
    assertTrue(
        assertThrows(
                DomainException.class, () -> validator.validate(List.of("missing_tool"), List.of()))
            .getMessage()
            .contains("unknown agent tool: missing_tool"));
  }

  @Test
  void rejectsInternalToolSelection() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> validator.validate(List.of(INTERNAL_TOOL_NAME), List.of()));
    assertTrue(error.getMessage().contains("internal tool"));
  }

  @Test
  void rejectsMissingAndMalformedToolLists() {
    assertEquals(
        "agent config tools is required",
        assertThrows(DomainException.class, () -> validator.validate(null, List.of()))
            .getMessage());
    assertEquals(
        "agent config tools must contain valid model-visible tool names:  read ",
        assertThrows(DomainException.class, () -> validator.validate(List.of(" read "), List.of()))
            .getMessage());
    assertEquals(
        "agent config tools must not contain duplicates: read",
        assertThrows(
                DomainException.class,
                () ->
                    validator.validate(
                        List.of(ENVIRONMENT_TOOL_NAME, ENVIRONMENT_TOOL_NAME), List.of()))
            .getMessage());
  }

  @Test
  void rejectsSubagentNameExceeding64Characters() {
    assertTrue(
        assertThrows(
                DomainException.class, () -> validator.validate(List.of(), List.of("x".repeat(65))))
            .getMessage()
            .contains("subagent name must be <= 64 characters"));
  }

  @Test
  void rejectsMissingAndMalformedSubagentNames() {
    assertEquals(
        "agent config subagents is required",
        assertThrows(DomainException.class, () -> validator.validate(List.of(), null))
            .getMessage());
    for (String name :
        List.of(" ", " agent", "agent ", "my:agent", "my/agent", "my@agent", "my\\agent")) {
      assertEquals(
          DomainErrorCode.VALIDATION,
          assertThrows(DomainException.class, () -> validator.validate(List.of(), List.of(name)))
              .code(),
          name);
    }
    assertDoesNotThrow(() -> validator.validate(List.of(), List.of("a".repeat(64))));
  }

  private static HarnessCatalog catalog() {
    List<Tool> files = BuiltinFileToolsTestSupport.fileTools();
    Tool task = mock(Tool.class);
    when(task.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "task",
                "task",
                "task",
                new InputSchema("{}", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(5)));
    return BuiltinToolCatalog.create(
        files.get(0),
        files.get(1),
        files.get(2),
        files.get(3),
        files.get(4),
        task,
        () -> {
          throw new UnsupportedOperationException("job execution not used in this fixture");
        });
  }
}
