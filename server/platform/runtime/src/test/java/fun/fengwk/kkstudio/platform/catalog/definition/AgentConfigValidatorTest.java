package fun.fengwk.kkstudio.platform.catalog.definition;

import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Agent 配置的校验：工具名语法、存在性与可见性、去重。 */
class AgentConfigValidatorTest {

  private static final String ENVIRONMENT_TOOL_NAME = "read";

  /** job_list 是内置 INTERNAL 工具：task 已是可选工具，Agent 不能在配置阶段选择 job_list。 */
  private static final String INTERNAL_TOOL_NAME = "job_list";

  private final HarnessCatalog builtins = catalog();
  private final AgentConfigValidator validator =
      new AgentConfigValidator(builtins, noPlugins(builtins));

  @Test
  void validatesExplicitPermissionSetsWithoutImplicitGrants() {
    var dto = new AgentCreateDTO();
    dto.setDriver("local");
    dto.setEnvironmentId(TestIds.next());
    dto.setRuntime("claude");
    assertEquals(List.of("READ"), dto.getCliPermissions());
    for (var permissions :
        List.of(
            List.<String>of(),
            List.of("DELETE"),
            List.of(
                "READ",
                "COLLABORATE",
                "ORGANIZE",
                "MANAGE_AGENT",
                "MANAGE_SCHEDULE",
                "MANAGE_RESOURCE",
                "SHARE",
                "DELETE"))) {
      dto.setCliPermissions(permissions);
      validator.from(201L, dto);
      assertEquals(permissions, dto.getCliPermissions());
    }
    dto.setCliPermissions(null);
    assertThrows(DomainException.class, () -> validator.from(201L, dto));
    for (var invalid :
        List.of(List.of("READ", "READ"), List.of("read"), List.of(" READ"), List.of("ADMIN"))) {
      dto.setCliPermissions(invalid);
      assertThrows(DomainException.class, () -> validator.from(201L, dto));
    }
  }

  @Test
  void acceptsSelectableBuiltinTools() {
    assertDoesNotThrow(
        () -> validator.validateAvailableTools(201L, List.of(ENVIRONMENT_TOOL_NAME, "task")));
  }

  @Test
  void rejectsUnknownToolName() {
    assertTrue(
        assertThrows(
                DomainException.class,
                () -> validator.validateAvailableTools(201L, List.of("missing_tool")))
            .getMessage()
            .contains("unknown agent tool: missing_tool"));
  }

  @Test
  void rejectsInternalToolSelection() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> validator.validateAvailableTools(201L, List.of(INTERNAL_TOOL_NAME)));
    assertTrue(error.getMessage().contains("internal tool"));
  }

  @Test
  void rejectsMissingAndMalformedToolLists() {
    assertEquals(
        "agent config tools is required",
        assertThrows(DomainException.class, () -> validator.validateAvailableTools(201L, null))
            .getMessage());
    assertEquals(
        "agent config tools must contain valid model-visible tool names:  read ",
        assertThrows(
                DomainException.class,
                () -> validator.validateAvailableTools(201L, List.of(" read ")))
            .getMessage());
    assertEquals(
        "agent config tools must not contain duplicates: read",
        assertThrows(
                DomainException.class,
                () ->
                    validator.validateAvailableTools(
                        201L, List.of(ENVIRONMENT_TOOL_NAME, ENVIRONMENT_TOOL_NAME)))
            .getMessage());
  }

  @Test
  void driverBranchesRejectForeignFieldsAndNormalizeLocalSelections() {
    var builtinForeign = new AgentCreateDTO();
    builtinForeign.setDriver("builtin");
    builtinForeign.setDefaultModelId(TestIds.next());
    builtinForeign.setRuntime("claude");
    assertEquals(
        "builtin Agent cannot define local runtime fields",
        assertThrows(DomainException.class, () -> validator.from(201L, builtinForeign))
            .getMessage());

    var localForeign = new AgentCreateDTO();
    localForeign.setDriver("local");
    localForeign.setEnvironmentId(TestIds.next());
    localForeign.setRuntime("claude");
    localForeign.setDefaultModelId(TestIds.next());
    assertEquals(
        "local Agent cannot define builtin fields",
        assertThrows(DomainException.class, () -> validator.from(201L, localForeign)).getMessage());

    localForeign.setDefaultModelId(null);
    localForeign.setVariant("default");
    assertThrows(DomainException.class, () -> validator.fromImport(localForeign));

    localForeign.setVariant(null);
    localForeign.setRuntime("claude");
    localForeign.setModel(" sonnet ");
    localForeign.setEffort(" high ");
    assertEquals(
        new AgentConfig.Local(
            localForeign.getEnvironmentId(), "claude", "sonnet", "high", null, List.of()),
        validator.from(201L, localForeign));

    var unknown = new AgentCreateDTO();
    unknown.setDriver("remote");
    assertEquals(
        "driver must be builtin or local",
        assertThrows(DomainException.class, () -> validator.from(201L, unknown)).getMessage());
  }

  private static HarnessCatalog catalog() {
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
        mock(ResourceReadGateway.class),
        task,
        () -> {
          throw new UnsupportedOperationException("job execution not used in this fixture");
        });
  }
}
