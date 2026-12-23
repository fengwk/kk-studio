package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.canvas.testing.TestCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** API orchestration 只提交 durable READY；查询、取消与人工解除保持原协议和 adapter best-effort hook。 */
class CanvasFunctionServiceTest {

  private static final UUID CANVAS = UUID.randomUUID();
  private static final UUID NODE = UUID.randomUUID();
  private static final UUID REQUEST = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-02-03T04:05:06.123Z");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(UUID.randomUUID(), "function-test", StudioRole.USER);

  /** start 提交 READY 状态并直接返回事务结果。 */
  @Test
  void startReturnsTheDurableReadyRun() {
    Fixture fixture = new Fixture();
    CanvasFunctionRun ready = run(CanvasFunctionRunStatus.READY);
    CanvasFunctionVersion expectedVersion = version();
    when(fixture.transactions.start(CANVAS, NODE, REQUEST.toString(), expectedVersion, PRINCIPAL))
        .thenReturn(new CanvasFunctionStartResult(ready, true));

    assertEquals(
        ready, fixture.service.start(CANVAS, NODE, REQUEST.toString(), expectedVersion, PRINCIPAL));
  }

  /** expectedVersion 是必填合同：缺失直接在应用服务边界拒绝，不触达事务。 */
  @Test
  void startRejectsMissingExpectedVersion() {
    Fixture fixture = new Fixture();
    assertThrows(
        NullPointerException.class,
        () -> fixture.service.start(CANVAS, NODE, REQUEST.toString(), null, PRINCIPAL));
    verify(fixture.transactions, never()).start(any(), any(), any(), any(), any());
  }

  /** get 先区分 Canvas node 不存在，再读取当前/最后 run。 */
  @Test
  void getDistinguishesMissingNodeAndMissingRun() {
    Fixture fixture = new Fixture();
    when(fixture.canvasStore.findNode(CANVAS, NODE)).thenReturn(Optional.empty());
    DomainException missingNode =
        assertThrows(DomainException.class, () -> fixture.service.get(CANVAS, NODE));
    assertEquals(DomainErrorCode.NOT_FOUND, missingNode.code());

    when(fixture.canvasStore.findNode(CANVAS, NODE))
        .thenReturn(Optional.of(mock(NodeRecord.class)));
    when(fixture.runRepository.findByNodeId(NODE)).thenReturn(Optional.empty());
    DomainException missingRun =
        assertThrows(DomainException.class, () -> fixture.service.get(CANVAS, NODE));
    assertEquals(DomainErrorCode.NOT_FOUND, missingRun.code());
  }

  /** READY/RUNNING cancel 转 CANCELLED 终态后触发 adapter 的 best-effort cancel hook。 */
  @Test
  void cancelInvokesTheExistingAdapterHook() {
    CanvasFunctionRun cancelled = run(CanvasFunctionRunStatus.CANCELLED);
    CanvasFunctionFrozenRun frozen = mock(CanvasFunctionFrozenRun.class);
    CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    CanvasFunctionDefinition definition = definition("test.function");
    when(adapter.functions()).thenReturn(List.of(definition));
    when(adapter.enabled()).thenReturn(true);
    when(adapter.unavailableReason()).thenReturn(null);
    CanvasFunctionCatalog catalog = CanvasFunctionCatalog.from(List.of(adapter));
    TestCanvasFunctionCatalogSource catalogSource = new TestCanvasFunctionCatalogSource(catalog);
    when(frozen.binding()).thenReturn(new CanvasFunctionBinding(definition));
    Fixture cancelFixture = new Fixture(catalogSource.source());
    when(cancelFixture.transactions.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL))
        .thenReturn(cancelled);
    when(cancelFixture.stateCodec.decode(cancelled.stateJson())).thenReturn(frozen);

    assertEquals(
        cancelled, cancelFixture.service.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL));
    verify(adapter).cancel(frozen);
    // cancel 只按函数名取一次当前目录租用，并在返回前释放。
    assertEquals(0, catalogSource.openLeases());
  }

  /** best-effort cancel：adapter hook 或冻结读取失败只记录告警，不得回滚已提交的 CANCELLED 终态。 */
  @Test
  void cancelStaysBestEffortWhenAdapterHookFails() {
    CanvasFunctionRun cancelled = run(CanvasFunctionRunStatus.CANCELLED);
    CanvasFunctionFrozenRun frozen = mock(CanvasFunctionFrozenRun.class);
    CanvasFunctionDefinition definition = definition("test.function");
    CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    when(adapter.functions()).thenReturn(List.of(definition));
    when(adapter.enabled()).thenReturn(true);
    when(adapter.unavailableReason()).thenReturn(null);
    doThrow(new IllegalStateException("hook failed")).when(adapter).cancel(frozen);
    TestCanvasFunctionCatalogSource catalogSource =
        new TestCanvasFunctionCatalogSource(CanvasFunctionCatalog.from(List.of(adapter)));
    when(frozen.binding()).thenReturn(new CanvasFunctionBinding(definition));
    Fixture fixture = new Fixture(catalogSource.source());
    when(fixture.transactions.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL))
        .thenReturn(cancelled);
    when(fixture.stateCodec.decode(cancelled.stateJson())).thenReturn(frozen);

    assertEquals(cancelled, fixture.service.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL));

    verify(adapter).cancel(frozen);
    // 失败路径同样必须释放租用。
    assertEquals(0, catalogSource.openLeases());
  }

  /** 冻结绑定已无法读取时，cancel 仍返回终态：best-effort hook 不允许把已提交状态变成错误。 */
  @Test
  void cancelStaysBestEffortWhenFrozenStateCannotBeRead() {
    CanvasFunctionRun cancelled = run(CanvasFunctionRunStatus.CANCELLED);
    CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    when(adapter.functions()).thenReturn(List.of(definition("test.function")));
    when(adapter.enabled()).thenReturn(true);
    TestCanvasFunctionCatalogSource catalogSource =
        new TestCanvasFunctionCatalogSource(CanvasFunctionCatalog.from(List.of(adapter)));
    Fixture fixture = new Fixture(catalogSource.source());
    when(fixture.transactions.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL))
        .thenReturn(cancelled);
    when(fixture.stateCodec.decode(cancelled.stateJson()))
        .thenThrow(new IllegalStateException("state unreadable"));

    assertEquals(cancelled, fixture.service.cancel(CANVAS, NODE, REQUEST.toString(), PRINCIPAL));

    verify(adapter, never()).cancel(any());
    assertEquals(0, catalogSource.openLeases());
  }

  /**
   * resolve UNKNOWN 状态：RESUME 回到 READY 且不调 cancel，CANCELLED 调 adapter cancel hook，FAILED 不调 cancel。
   */
  @Test
  void resolveHandlesResolutionsAndCancelsWhenAppropriate() {
    CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    CanvasFunctionDefinition definition = definition("test.function");
    when(adapter.functions()).thenReturn(List.of(definition));
    when(adapter.enabled()).thenReturn(true);
    when(adapter.unavailableReason()).thenReturn(null);
    CanvasFunctionCatalog catalog = CanvasFunctionCatalog.from(List.of(adapter));
    Fixture fixture = new Fixture(new TestCanvasFunctionCatalogSource(catalog).source());

    // 1. RESUME -> READY (不调 adapter.cancel)
    CanvasFunctionRun resumed = run(CanvasFunctionRunStatus.READY);
    when(fixture.transactions.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.RESUME,
            "verified",
            PRINCIPAL))
        .thenReturn(resumed);
    assertEquals(
        resumed,
        fixture.service.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.RESUME,
            "verified",
            PRINCIPAL));
    verify(adapter, never()).cancel(any());

    // 2. CANCELLED -> CANCELLED (调用 adapter.cancel)
    CanvasFunctionRun cancelled = run(CanvasFunctionRunStatus.CANCELLED);
    CanvasFunctionFrozenRun frozen = mock(CanvasFunctionFrozenRun.class);
    when(frozen.binding()).thenReturn(new CanvasFunctionBinding(definition));
    when(fixture.transactions.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.CANCELLED,
            "confirmed cancelled",
            PRINCIPAL))
        .thenReturn(cancelled);
    when(fixture.stateCodec.decode(cancelled.stateJson())).thenReturn(frozen);

    assertEquals(
        cancelled,
        fixture.service.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.CANCELLED,
            "confirmed cancelled",
            PRINCIPAL));
    verify(adapter).cancel(frozen);

    // 3. FAILED -> FAILED (不调 adapter.cancel)
    CanvasFunctionRun failed =
        new CanvasFunctionRun(
            NODE,
            REQUEST,
            PRINCIPAL.userId(),
            0,
            CanvasFunctionRunStatus.FAILED,
            1,
            "FAILED",
            "{\"stage\":\"FAILED\"}",
            "confirmed failed",
            NOW,
            NOW);
    when(fixture.transactions.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.FAILED,
            "confirmed failed",
            PRINCIPAL))
        .thenReturn(failed);
    assertEquals(
        failed,
        fixture.service.resolve(
            CANVAS,
            NODE,
            REQUEST.toString(),
            CanvasFunctionUnknownResolution.FAILED,
            "confirmed failed",
            PRINCIPAL));
  }

  private static CanvasFunctionRun run(CanvasFunctionRunStatus status) {
    return new CanvasFunctionRun(
        NODE,
        REQUEST,
        PRINCIPAL.userId(),
        0,
        status,
        status == CanvasFunctionRunStatus.READY ? 0 : 1,
        status.name(),
        "{\"stage\":\"" + status.name() + "\"}",
        status == CanvasFunctionRunStatus.UNKNOWN ? "unknown reason" : null,
        NOW,
        NOW);
  }

  private static CanvasFunctionDefinition definition(String name) {
    return CanvasFunctionDefinition.of(
        name,
        "Description",
        CanvasJson.parseObject(
            "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}"),
        CanvasResourceKind.IMAGE,
        new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 1, Map.of()));
  }

  private static CanvasFunctionVersion version() {
    return new CanvasFunctionVersion(
        CanvasFunctionCatalog.definitionFingerprint(definition("dummy.fn")));
  }

  private static final class Fixture {
    private final PostgresqlCanvasStore canvasStore = mock(PostgresqlCanvasStore.class);
    private final PostgresqlCanvasFunctionRunRepository runRepository =
        mock(PostgresqlCanvasFunctionRunRepository.class);
    private final CanvasFunctionRunTransactions transactions =
        mock(CanvasFunctionRunTransactions.class);
    private final CanvasFunctionRunStateCodec stateCodec = mock(CanvasFunctionRunStateCodec.class);
    private final CanvasFunctionService service;

    private Fixture() {
      this(
          new TestCanvasFunctionCatalogSource(CanvasFunctionCatalog.from(List.of(dummyAdapter())))
              .source());
    }

    private Fixture(PluginCanvasFunctionCatalogSource catalogSource) {
      when(transactions.actorEligible(any(), any())).thenReturn(true);
      service =
          new CanvasFunctionService(
              canvasStore, runRepository, transactions, catalogSource, stateCodec);
    }

    private static CanvasFunctionAdapter dummyAdapter() {
      CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
      when(adapter.functions()).thenReturn(List.of(definition("dummy.fn")));
      when(adapter.enabled()).thenReturn(true);
      return adapter;
    }
  }
}
