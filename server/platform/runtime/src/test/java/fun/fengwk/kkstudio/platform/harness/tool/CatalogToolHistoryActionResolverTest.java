package fun.fengwk.kkstudio.platform.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderer;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@link CatalogToolHistoryActionResolver} 单元测试：直接经过真实 {@link HarnessCatalog} 与冻结绑定校验。 */
class CatalogToolHistoryActionResolverTest {

  private static final String TOOL_NAME = "read";
  private static final EnvironmentId ENV_ID = new EnvironmentId(UUID.randomUUID());

  @Test
  void constructorRequiresNonNullCatalog() {
    assertThrows(NullPointerException.class, () -> new CatalogToolHistoryActionResolver(null));
  }

  @Test
  void resolveRequiresNonNullBindingAndCall() {
    ToolDescriptor descriptor = testDescriptor(TOOL_NAME);
    CatalogToolHistoryActionResolver resolver =
        new CatalogToolHistoryActionResolver(new HarnessCatalog(List.of()));
    ToolBinding binding = binding(descriptor, EnvironmentSupport.NONE, null, null);
    ToolCall call = new ToolCall("call-1", TOOL_NAME, "{}");

    assertThrows(NullPointerException.class, () -> resolver.resolve(null, call));
    assertThrows(NullPointerException.class, () -> resolver.resolve(binding, null));
  }

  @Test
  void matchingToolWithRendererReturnsRenderedText() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    when(renderer.render(any())).thenReturn(Optional.of("read the project board"));
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolCall call = new ToolCall("call-1", TOOL_NAME, "{}");

    Optional<String> action =
        resolver.resolve(binding(tool.descriptor(), EnvironmentSupport.NONE, null, null), call);

    assertEquals(Optional.of("read the project board"), action);
  }

  @Test
  void matchingToolWhenRendererReturnsEmptyReturnsEmpty() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    when(renderer.render(any())).thenReturn(Optional.empty());
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);

    assertTrue(
        resolver
            .resolve(
                binding(tool.descriptor(), EnvironmentSupport.NONE, null, null),
                new ToolCall("call-1", TOOL_NAME, "{}"))
            .isEmpty());
  }

  @Test
  void rendererFailurePropagates() {
    ToolHistoryRenderer renderer =
        request -> {
          throw new IllegalStateException("renderer failed");
        };
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolBinding binding = binding(tool.descriptor(), EnvironmentSupport.NONE, null, null);

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> resolver.resolve(binding, new ToolCall("call-1", TOOL_NAME, "{}")));
    assertEquals("renderer failed", error.getMessage());
  }

  @Test
  void mismatchedDefinitionReturnsEmptyAndNeverCallsRenderer() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    Tool currentTool =
        tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(currentTool);
    ToolDescriptor changed =
        new ToolDescriptor(
            TOOL_NAME,
            "changed description",
            TOOL_NAME,
            new InputSchema("{}", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(30));
    ToolBinding frozen = binding(changed, EnvironmentSupport.NONE, null, null);

    assertTrue(resolver.resolve(frozen, new ToolCall("call-1", TOOL_NAME, "{}")).isEmpty());
    verify(renderer, never()).render(any());
  }

  @Test
  void mismatchedRequirementsReturnsEmptyAndNeverCallsRenderer() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    Tool tool =
        tool(testDescriptor(TOOL_NAME), ToolRequirements.environment(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolBinding binding = binding(tool.descriptor(), EnvironmentSupport.NONE, null, null);

    assertTrue(resolver.resolve(binding, new ToolCall("call-1", TOOL_NAME, "{}")).isEmpty());
    verify(renderer, never()).render(any());
  }

  @Test
  void toolNotFoundInCatalogReturnsEmpty() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver =
        new CatalogToolHistoryActionResolver(new HarnessCatalog(List.of()));

    assertTrue(
        resolver
            .resolve(
                binding(tool.descriptor(), EnvironmentSupport.NONE, null, null),
                new ToolCall("call-1", TOOL_NAME, "{}"))
            .isEmpty());
    verify(renderer, never()).render(any());
  }

  @Test
  void callNameDiffersFromBindingNameReturnsEmptyAndNeverCallsRenderer() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);

    assertTrue(
        resolver
            .resolve(
                binding(tool.descriptor(), EnvironmentSupport.NONE, null, null),
                new ToolCall("call-1", "other_tool", "{}"))
            .isEmpty());
    verify(renderer, never()).render(any());
  }

  @Test
  void unclassifiedCatalogFailurePropagates() {
    IllegalStateException failure = new IllegalStateException("requirements read failed");
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.empty());
    when(tool.requirements()).thenThrow(failure);
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolBinding binding = binding(tool.descriptor(), EnvironmentSupport.NONE, null, null);

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> resolver.resolve(binding, new ToolCall("call-1", TOOL_NAME, "{}")));
    assertSame(failure, thrown);
  }

  @Test
  void toolWithoutHistoryRendererReturnsEmpty() {
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.empty());
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);

    assertTrue(
        resolver
            .resolve(
                binding(tool.descriptor(), EnvironmentSupport.NONE, null, null),
                new ToolCall("call-1", TOOL_NAME, "{}"))
            .isEmpty());
  }

  @Test
  void renderRequestReceivesExactCallAndFrozenEnvironmentName() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    when(renderer.render(any())).thenReturn(Optional.of("action"));
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.routed(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolCall call = new ToolCall("call-9", TOOL_NAME, "{}");

    resolver.resolve(binding(tool.descriptor(), EnvironmentSupport.ROUTED, ENV_ID, "dev"), call);

    ArgumentCaptor<ToolHistoryRenderRequest> captor =
        ArgumentCaptor.forClass(ToolHistoryRenderRequest.class);
    verify(renderer).render(captor.capture());
    assertEquals(call, captor.getValue().call());
    assertEquals("dev", captor.getValue().environmentName());
  }

  @Test
  void renderRequestReceivesNullEnvironmentNameWhenBindingHasNoEnvironment() {
    ToolHistoryRenderer renderer = mock(ToolHistoryRenderer.class);
    when(renderer.render(any())).thenReturn(Optional.of("action"));
    Tool tool = tool(testDescriptor(TOOL_NAME), ToolRequirements.none(), Optional.of(renderer));
    CatalogToolHistoryActionResolver resolver = resolverWith(tool);
    ToolCall call = new ToolCall("call-1", TOOL_NAME, "{}");

    resolver.resolve(binding(tool.descriptor(), EnvironmentSupport.NONE, null, null), call);

    ArgumentCaptor<ToolHistoryRenderRequest> captor =
        ArgumentCaptor.forClass(ToolHistoryRenderRequest.class);
    verify(renderer).render(captor.capture());
    assertEquals(call, captor.getValue().call());
    assertNull(captor.getValue().environmentName());
  }

  private static CatalogToolHistoryActionResolver resolverWith(Tool tool) {
    return new CatalogToolHistoryActionResolver(
        new HarnessCatalog(
            List.of(
                new ToolContribution(
                    new AgentToolDefinition(tool.descriptor(), ToolVisibility.SELECTABLE), tool))));
  }

  private static Tool tool(
      ToolDescriptor descriptor,
      ToolRequirements requirements,
      Optional<ToolHistoryRenderer> renderer) {
    Tool tool = mock(Tool.class);
    when(tool.descriptor()).thenReturn(descriptor);
    when(tool.requirements()).thenReturn(requirements);
    when(tool.historyRenderer()).thenReturn(renderer);
    return tool;
  }

  private static ToolDescriptor testDescriptor(String name) {
    return new ToolDescriptor(
        name,
        "description",
        name,
        new InputSchema("{}", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }

  private static ToolBinding binding(
      ToolDescriptor descriptor,
      EnvironmentSupport environmentSupport,
      EnvironmentId environmentId,
      String environmentName) {
    return new ToolBinding(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
        environmentSupport,
        environmentId,
        environmentName,
        environmentId == null ? null : "/workspace");
  }
}
