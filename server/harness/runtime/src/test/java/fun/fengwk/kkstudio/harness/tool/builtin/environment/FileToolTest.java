package fun.fengwk.kkstudio.harness.tool.builtin.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.BoundEnvironment;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * {@link FileTool} 的逐调用路由契约。
 *
 * <p>验证三类执行位置：{@code resource://} 路径只走 {@link ResourceReadGateway}、绝对路径只走绑定的 {@link
 * BoundEnvironment}、无环境时本地路径在派发前返回「未执行」。
 */
class FileToolTest {

  private static final EnvironmentCapabilityDescriptor FS_READ =
      EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ);

  private static final Long ROOT_SESSION_ID = TestIds.id(28001L);

  @Test
  void descriptorReusesCapabilitySchemaAndDeclaresOperationEnvironmentSupport() {
    FileTool readTool = fileTool(FileTool.Operation.READ);
    ToolDescriptor descriptor = readTool.descriptor();

    assertEquals("read", descriptor.name());
    assertEquals("read", descriptor.rendererKey());
    assertEquals(ToolSideEffect.READ_ONLY, descriptor.sideEffect());
    assertEquals(
        ToolArgumentCanonicalizer.modelSchema("read", FS_READ.inputSchema()),
        descriptor.inputSchema());
    assertEquals(FS_READ.defaultTimeout(), descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());

    ToolRequirements readRequirements = readTool.requirements();
    assertEquals(EnvironmentSupport.ROUTED, readRequirements.environmentSupport());

    // write、edit、grep、find 只能作用于环境路径，声明为 REQUIRED 以获得环境调度亲和与离线等待。
    assertEquals(
        EnvironmentSupport.REQUIRED,
        fileTool(FileTool.Operation.WRITE).requirements().environmentSupport());
    assertEquals(
        EnvironmentSupport.REQUIRED,
        fileTool(FileTool.Operation.EDIT).requirements().environmentSupport());
    assertEquals(
        EnvironmentSupport.REQUIRED,
        fileTool(FileTool.Operation.GREP).requirements().environmentSupport());
    assertEquals(
        EnvironmentSupport.REQUIRED,
        fileTool(FileTool.Operation.FIND).requirements().environmentSupport());
  }

  @Test
  void constructorRequiresGateway() {
    assertThrows(NullPointerException.class, () -> new FileTool(FileTool.Operation.READ, null));
  }

  /** read resource URI 时由平台资源网关执行，不要求 Environment。 */
  @Test
  void resourceReadDispatchesToPlatform() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    ToolResult expected =
        new ToolResult("c1", List.of(new TextResultContent("resource")), false, "{}");
    FileTool tool = new FileTool(FileTool.Operation.READ, gateway);
    ToolExecutionRequest request =
        request(tool, "{\"path\":\"resource://files/11111111-2222-3333-4444-555555555555\"}", null);
    when(gateway.read(same(request), any())).thenReturn(expected);

    assertSame(expected, tool.execute(request, partial -> {}).result());
  }

  @Test
  void rejectsInvalidReadWindowBeforeEitherDispatch() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    BoundEnvironment environment = mock(BoundEnvironment.class);
    FileTool tool = new FileTool(FileTool.Operation.READ, gateway);
    for (String path :
        List.of("/srv/a.txt", "resource://files/11111111-2222-3333-4444-555555555555")) {
      var request = request(tool, "{\"path\":\"" + path + "\",\"limit\":2001}", environment);
      ToolResult result = tool.execute(request, ignored -> {}).result();
      assertTrue(result.error());
      assertTrue(((TextResultContent) result.contents().getFirst()).text().contains("limit"));
    }
    verify(environment, never()).execute(any(), any(), any());
    verify(gateway, never()).read(any(), any());
  }

  /** Resource URI 不允许通过 write/edit/find/grep 访问。 */
  @Test
  void resourceUrisAreReadOnly() throws Exception {
    FileTool tool = fileTool(FileTool.Operation.WRITE);
    ToolExecutionRequest request =
        request(
            tool,
            "{\"path\":\"resource://files/11111111-2222-3333-4444-555555555555\",\"content\":\"x\"}",
            null);
    ToolResult result = tool.execute(request, partial -> {}).result();
    assertTrue(result.error());
    assertTrue(((TextResultContent) result.contents().get(0)).text().contains("read-only"));
  }

  /** 本地绝对路径在绑定环境上执行同名 capability，不触碰平台资源读取。 */
  @Test
  void absolutePathsExecuteOnTheBoundEnvironmentOnly() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    BoundEnvironment environment = mock(BoundEnvironment.class);
    ToolResult expected =
        new ToolResult("c1", List.of(new TextResultContent("env result")), false, "{}");
    FileTool tool = new FileTool(FileTool.Operation.READ, gateway);
    ToolExecutionRequest request = request(tool, "{\"path\":\"/srv/repo/a.txt\"}", environment);
    when(environment.execute(same(FS_READ), same(request), any())).thenReturn(expected);

    assertSame(expected, tool.execute(request, partial -> {}).result());
    verify(environment).execute(same(FS_READ), same(request), any());
    verify(gateway, never()).read(any(), any());
  }

  /** 无 Environment 时本地路径不派发，并明确提示选择 Environment。 */
  @Test
  void absolutePathsWithoutEnvironmentAreNotExecuted() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    FileTool tool = new FileTool(FileTool.Operation.WRITE, gateway);
    ToolExecutionRequest request =
        request(tool, "{\"path\":\"/srv/repo/a.txt\",\"content\":\"x\"}", null);

    ToolResult result = tool.execute(request, partial -> {}).result();
    assertTrue(result.error());
    String message = ((TextResultContent) result.contents().get(0)).text();
    assertTrue(message.contains("needs an Environment"), message);
    assertTrue(message.contains("The tool was not executed."), message);
    verifyNoInteractions(gateway);
  }

  @Test
  void localReadWithoutEnvironmentMatchesCapabilityError() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    FileTool file = new FileTool(FileTool.Operation.READ, gateway);
    var capability = new EnvironmentCapabilityTool(file.descriptor(), FS_READ);
    var request = request(file, "{\"path\":\"/srv/repo/a.txt\"}", null);
    var expected = capability.execute(request, partial -> {}).result();
    assertEquals(request.call().id(), expected.toolCallId());
    assertTrue(expected.error());
    assertEquals(expected, file.execute(request, partial -> {}).result());
    verifyNoInteractions(gateway);
  }

  /** 环境执行失败的文案若未带执行事实，则补足「结果无法确认」；已带事实的文案不重复包装。 */
  @Test
  void environmentErrorsWithoutGuidanceAreWrappedAsUncertain() throws Exception {
    ResourceReadGateway gateway = mock(ResourceReadGateway.class);
    BoundEnvironment environment = mock(BoundEnvironment.class);
    FileTool tool = new FileTool(FileTool.Operation.READ, gateway);
    ToolExecutionRequest request = request(tool, "{\"path\":\"/srv/repo/a.txt\"}", environment);
    when(environment.execute(any(), any(), any()))
        .thenReturn(ToolResult.error("c1", "path missing"));

    String message =
        ((TextResultContent) tool.execute(request, partial -> {}).result().contents().get(0))
            .text();
    assertTrue(message.contains("path missing"), message);
    assertTrue(message.contains("cannot be confirmed"), message);
  }

  @Test
  void executeRequiresNonNullArguments() {
    FileTool tool = fileTool(FileTool.Operation.READ);
    ToolExecutionRequest request = request(tool, "{\"path\":\"/srv/a.txt\"}", null);
    assertThrows(NullPointerException.class, () -> tool.execute(null, partial -> {}));
    assertThrows(NullPointerException.class, () -> tool.execute(request, null));
  }

  private static FileTool fileTool(FileTool.Operation operation) {
    return new FileTool(operation, mock(ResourceReadGateway.class));
  }

  private static ToolExecutionRequest request(
      FileTool tool, String argumentsJson, BoundEnvironment environment) {
    ToolExecutionContext context =
        new ToolExecutionContext(
            TestIds.id(25001L),
            TestIds.id(25002L),
            ROOT_SESSION_ID,
            Instant.now(),
            TurnMediaCapabilities.NONE,
            Optional.ofNullable(environment),
            null);
    return new ToolExecutionRequest(
        tool.descriptor(),
        new ToolCall("c1", tool.descriptor().name(), argumentsJson),
        Duration.ZERO,
        context);
  }
}
