package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.ContributionId;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderKind;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.catalog.tool.SelectableTool;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolBindingMismatchException;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link PluginRuntimeToolCatalogSource} 的生产实现自动化测试。
 *
 * <p>测试覆盖：
 *
 * <ul>
 *   <li>租用当前快照；
 *   <li>严格 require 各 mismatch reason（NOT_FOUND, DEFINITION, CONTRIBUTOR, REQUIREMENTS）；
 *   <li>冻结 Harness 工具（含内部工具的规划索引与选择面）；
 *   <li>冻结失败关闭已取 runtime lease 且 cleanup suppressed；
 *   <li>close 幂等及关闭后操作拒绝。
 * </ul>
 */
class PluginRuntimeToolCatalogSourceTest {

  private static final String PLUGIN_ID = "plugin.demo";
  private static final long CONFIG_REVISION = 2L;

  private static final ContributorId HOST_CONTRIBUTOR_ID = new ContributorId("app.host.tools");
  private static final ContributorId BUILTIN_CONTRIBUTOR_ID = new ContributorId("builtin.system");

  private PluginCatalogRuntime runtime;
  private PluginCatalogRuntime.Lease currentRuntimeLease;
  private PluginCatalogSnapshot currentSnapshot;
  private HarnessCatalog currentHarnessCatalog;

  private ToolContribution hostTool;
  private ToolContribution builtinTool;

  @BeforeEach
  void setUp() {
    runtime = mock(PluginCatalogRuntime.class);
    currentRuntimeLease = mock(PluginCatalogRuntime.Lease.class);
    currentSnapshot = mock(PluginCatalogSnapshot.class);
    currentHarnessCatalog = mock(HarnessCatalog.class);

    when(currentRuntimeLease.snapshot()).thenReturn(currentSnapshot);
    when(currentSnapshot.harnessCatalog()).thenReturn(currentHarnessCatalog);

    PluginCatalogSnapshot.ConfiguredPlugin configuredPlugin =
        new PluginCatalogSnapshot.ConfiguredPlugin(
            new PluginDescriptor(PLUGIN_ID, "Demo Plugin", "1.0.0"),
            new PluginConfig(CONFIG_REVISION, "{}"),
            mock(PluginInstance.class));

    when(currentSnapshot.configuredPlugins()).thenReturn(List.of(configuredPlugin));

    hostTool =
        createContribution(
            HOST_CONTRIBUTOR_ID,
            "echo-tool",
            "echo-tool",
            "Echo description",
            ToolVisibility.SELECTABLE,
            ToolRequirements.none());

    builtinTool =
        createContribution(
            BUILTIN_CONTRIBUTOR_ID,
            "calc-tool",
            "calc-tool",
            "Calculator description",
            ToolVisibility.SELECTABLE,
            ToolRequirements.none());

    when(currentHarnessCatalog.tools()).thenReturn(List.of(hostTool, builtinTool));
    when(currentHarnessCatalog.findTool(anyString()))
        .thenAnswer(
            invocation -> {
              String name = invocation.getArgument(0);
              return currentHarnessCatalog.tools().stream()
                  .filter(tool -> tool.definition().descriptor().name().equals(name))
                  .findFirst();
            });
    when(currentHarnessCatalog.selectableTools()).thenReturn(List.of(hostTool, builtinTool));
    // 生产 Lease 会读取快照冻结的 contributor provider；这里提供与setUp中两个 contributor 一致的映射。
    when(currentSnapshot.providers())
        .thenReturn(
            Map.of(
                HOST_CONTRIBUTOR_ID,
                new ToolProviderDTO(ToolProviderKind.APP, "app.host.tools", "Host Tools"),
                BUILTIN_CONTRIBUTOR_ID,
                new ToolProviderDTO(
                    ToolProviderKind.APP, BUILTIN_CONTRIBUTOR_ID.value(), "Test Host")));

    when(runtime.acquire()).thenReturn(currentRuntimeLease);
  }

  // =========================================================================
  // 1. Current / History acquire 测试
  // =========================================================================

  @Test
  void acquire_returnsLeaseOverTheCurrentSnapshot() {
    // 意图：验证 acquire 租用当前快照，暴露其 Harness 目录与冻结工具目录
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    RuntimeToolCatalogSource.Lease lease = source.acquire();

    assertNotNull(lease);
    assertNotNull(lease.catalog());
    verify(runtime, times(1)).acquire();
  }

  @Test
  void acquire_whenRuntimeFails_propagatesExceptionDirectly() {
    // 意图：验证当底层 runtime 抛出异常时直接原样向上传播
    when(runtime.acquire())
        .thenThrow(new IllegalStateException("plugin catalog runtime is closed"));

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    IllegalStateException ex = assertThrows(IllegalStateException.class, source::acquire);
    assertEquals("plugin catalog runtime is closed", ex.getMessage());
  }

  // =========================================================================
  // 3. 冻结 Harness 目录
  // =========================================================================

  @Test
  void freezeHarnessIndexesInternalToolsButOnlyExposesSelectableTools() {
    ToolContribution internalHarness =
        createContribution(
            BUILTIN_CONTRIBUTOR_ID,
            "harness-internal",
            "harness-internal",
            "Internal harness tool",
            ToolVisibility.INTERNAL,
            ToolRequirements.none());
    when(currentHarnessCatalog.tools()).thenReturn(List.of(hostTool, internalHarness));
    when(currentHarnessCatalog.selectableTools()).thenReturn(List.of(hostTool));

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalog catalog = source.acquire().catalog();

    assertEquals(
        List.of(hostTool),
        catalog.selectableTools().stream().map(SelectableTool::contribution).toList());
    assertSame(hostTool, catalog.findTool("echo-tool").orElseThrow());
    assertSame(internalHarness, catalog.findTool("harness-internal").orElseThrow());
    assertTrue(catalog.findTool("non-existent").isEmpty());
  }

  // =========================================================================
  // 4. 冻结失败关闭已取 runtime lease 且 cleanup suppressed
  // =========================================================================

  @Test
  void openFailure_closesAcquiredSnapshotLease() {
    // 意图：验证构建冻结目录失败时，已从 runtime 取得的 snapshotLease 被安全关闭，不泄漏快照引用
    when(currentSnapshot.providers()).thenReturn(Map.of());

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    assertThrows(IllegalStateException.class, source::acquire);
    verify(currentRuntimeLease, times(1)).close();
  }

  @Test
  void openFailure_whenLeaseCloseThrows_suppressesCleanupExceptionAndPreservesPrimary() {
    // 意图：验证构建冻结目录失败且 snapshotLease.close 也抛出异常时，清理异常以 suppressed 附加，主异常原样传播
    when(currentSnapshot.providers()).thenReturn(Map.of());

    RuntimeException cleanupException = new RuntimeException("lease close cleanup failed");
    doThrow(cleanupException).when(currentRuntimeLease).close();

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    IllegalStateException primary = assertThrows(IllegalStateException.class, source::acquire);

    assertTrue(primary.getMessage().contains("contributor has no provider: app.host.tools"));
    Throwable[] suppressed = primary.getSuppressed();
    assertEquals(1, suppressed.length);
    assertSame(cleanupException, suppressed[0]);
  }

  @Test
  void openFailure_whenFatalErrorOccurs_suppressesCleanupException() {
    // 意图：验证在抛出 Error 等致命错误时，snapshotLease 同样被关闭，且 cleanup 异常被正确附加
    when(currentSnapshot.providers()).thenThrow(new AssertionError("fatal catalog read error"));

    RuntimeException cleanupException = new RuntimeException("cleanup failure");
    doThrow(cleanupException).when(currentRuntimeLease).close();

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    AssertionError fatal = assertThrows(AssertionError.class, source::acquire);

    assertEquals("fatal catalog read error", fatal.getMessage());
    Throwable[] suppressed = fatal.getSuppressed();
    assertEquals(1, suppressed.length);
    assertSame(cleanupException, suppressed[0]);
  }

  @Test
  void openFailure_whenFatalErrorOccursAndLeaseCloseThrowsSameError_doesNotSelfSuppress() {
    // 冻结与关闭共享同一 Error：仍传播原实例，不附加自身。
    AssertionError fatal = new AssertionError("fatal catalog read error");
    when(currentSnapshot.providers()).thenThrow(fatal);
    doThrow(fatal).when(currentRuntimeLease).close();

    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);

    AssertionError thrown = assertThrows(AssertionError.class, source::acquire);

    assertSame(fatal, thrown);
    assertEquals(0, thrown.getSuppressed().length);
    verify(currentRuntimeLease, times(1)).close();
  }

  // =========================================================================
  // 5. 严格 require 各 mismatch reason
  // =========================================================================

  @Test
  void require_success_forHostTool() {
    // 意图：验证当 binding 的各项要素与宿主工具完全一致时成功返回对应 ToolContribution
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    ToolBinding binding =
        new ToolBinding(
            hostTool.definition(),
            new ContributorBinding("app.host.tools", "echo-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolContribution matched = lease.require(binding);
    assertSame(hostTool, matched);
  }

  @Test
  void require_success_forBuiltinTool() {
    // 意图：验证内置工具同样按冻结定义通过 require 校验
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    ToolBinding binding =
        new ToolBinding(
            builtinTool.definition(),
            new ContributorBinding("builtin.system", "calc-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolContribution matched = lease.require(binding);
    assertSame(builtinTool, matched);
  }

  @Test
  void require_mismatch_toolNotFound_failsWithNotFoundReason() {
    // 意图：验证 binding 请求的工具在冻结目录中不存在时拒绝并报告 NOT_FOUND mismatch
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    AgentToolDefinition missingDefinition =
        new AgentToolDefinition(
            createDescriptor("missing-tool", "Missing tool description"),
            ToolVisibility.SELECTABLE);

    ToolBinding binding =
        new ToolBinding(
            missingDefinition,
            new ContributorBinding("app.host.tools", "missing-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolBindingMismatchException ex =
        assertThrows(ToolBindingMismatchException.class, () -> lease.require(binding));
    assertEquals(ToolBindingMismatchException.Reason.NOT_FOUND, ex.reason());
    assertTrue(ex.getMessage().contains("Frozen tool definition missing-tool is not registered"));
  }

  @Test
  void require_mismatch_definition_failsWithDefinitionReason() {
    // 意图：验证工具名存在但其 AgentToolDefinition 漂移时拒绝并报告 DEFINITION mismatch
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    AgentToolDefinition driftedDefinition =
        new AgentToolDefinition(
            createDescriptor("echo-tool", "Drifted different description"),
            ToolVisibility.SELECTABLE);

    ToolBinding binding =
        new ToolBinding(
            driftedDefinition,
            new ContributorBinding("app.host.tools", "echo-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolBindingMismatchException ex =
        assertThrows(ToolBindingMismatchException.class, () -> lease.require(binding));
    assertEquals(ToolBindingMismatchException.Reason.DEFINITION, ex.reason());
    assertTrue(ex.getMessage().contains("does not match its catalog definition"));
  }

  @Test
  void require_mismatch_contributorId_failsWithContributorReason() {
    // 意图：验证 contributorId 不一致时拒绝并报告 CONTRIBUTOR mismatch
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    ToolBinding binding =
        new ToolBinding(
            hostTool.definition(),
            new ContributorBinding("other.contributor", "echo-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolBindingMismatchException ex =
        assertThrows(ToolBindingMismatchException.class, () -> lease.require(binding));
    assertEquals(ToolBindingMismatchException.Reason.CONTRIBUTOR, ex.reason());
    assertTrue(ex.getMessage().contains("does not match the catalog contribution"));
  }

  @Test
  void require_mismatch_localName_failsWithContributorReason() {
    // 意图：验证 contributor localName 不一致时拒绝并报告 CONTRIBUTOR mismatch
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    ToolBinding binding =
        new ToolBinding(
            hostTool.definition(),
            new ContributorBinding("app.host.tools", "other-local"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);

    ToolBindingMismatchException ex =
        assertThrows(ToolBindingMismatchException.class, () -> lease.require(binding));
    assertEquals(ToolBindingMismatchException.Reason.CONTRIBUTOR, ex.reason());
    assertTrue(ex.getMessage().contains("does not match the catalog contribution"));
  }

  @Test
  void require_mismatch_environmentSupport_failsWithRequirementsReason() {
    // 意图：验证 binding environmentSupport 与目录 requirements 不一致时拒绝并报告 REQUIREMENTS mismatch
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    // 目录中的 hostTool 的 requirements 是 NONE，而 binding 声明 OPTIONAL
    ToolBinding binding =
        new ToolBinding(
            hostTool.definition(),
            new ContributorBinding("app.host.tools", "echo-tool"),
            EnvironmentSupport.ROUTED,
            null,
            null,
            null);

    ToolBindingMismatchException ex =
        assertThrows(ToolBindingMismatchException.class, () -> lease.require(binding));
    assertEquals(ToolBindingMismatchException.Reason.REQUIREMENTS, ex.reason());
    assertTrue(
        ex.getMessage()
            .contains("Frozen tool environment requirement does not match catalog requirements"));
  }

  @Test
  void require_rejectsNullBinding() {
    // 意图：验证 require 拒绝 null binding 并抛出 NullPointerException
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    assertThrows(NullPointerException.class, () -> lease.require(null));
  }

  // =========================================================================
  // 6. Close 幂等及关闭后操作拒绝
  // =========================================================================

  @Test
  void close_isIdempotent() {
    // 意图：验证 Lease.close() 多次调用幂等，底层 runtime snapshotLease.close() 仅被调用恰好一次
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    lease.close();
    lease.close();
    lease.close();

    verify(currentRuntimeLease, times(1)).close();
  }

  @Test
  void closedLease_rejectsAllOperations() {
    // 意图：验证租用关闭后，所有方法均确定性抛出 IllegalStateException("runtime tool catalog lease is closed")
    PluginRuntimeToolCatalogSource source = new PluginRuntimeToolCatalogSource(runtime);
    RuntimeToolCatalogSource.Lease lease = source.acquire();

    lease.close();

    IllegalStateException catalogEx = assertThrows(IllegalStateException.class, lease::catalog);
    assertEquals("runtime tool catalog lease is closed", catalogEx.getMessage());

    ToolBinding binding =
        new ToolBinding(
            hostTool.definition(),
            new ContributorBinding("app.host.tools", "echo-tool"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);
    IllegalStateException requireEx =
        assertThrows(IllegalStateException.class, () -> lease.require(binding));
    assertEquals("runtime tool catalog lease is closed", requireEx.getMessage());
  }

  // =========================================================================
  // 构造器前置校验
  // =========================================================================

  @Test
  void constructor_rejectsNullArguments() {
    // 意图：验证 PluginRuntimeToolCatalogSource 构造器拒绝 null 依赖
    assertThrows(NullPointerException.class, () -> new PluginRuntimeToolCatalogSource(null));
  }

  // =========================================================================
  // 辅助方法
  // =========================================================================

  private static ToolDescriptor createDescriptor(String name, String description) {
    return new ToolDescriptor(
        name,
        description,
        name,
        new InputSchema("{}", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }

  private static ToolContribution createContribution(
      ContributorId contributorId,
      String localName,
      String toolName,
      String description,
      ToolVisibility visibility,
      ToolRequirements requirements) {
    ContributionId id = new ContributionId(contributorId, localName);
    ToolDescriptor descriptor = createDescriptor(toolName, description);
    AgentToolDefinition definition = new AgentToolDefinition(descriptor, visibility);
    Tool tool = mock(Tool.class);
    when(tool.descriptor()).thenReturn(descriptor);
    when(tool.requirements()).thenReturn(requirements);
    return new ToolContribution(id, definition, tool, requirements, 0);
  }
}
