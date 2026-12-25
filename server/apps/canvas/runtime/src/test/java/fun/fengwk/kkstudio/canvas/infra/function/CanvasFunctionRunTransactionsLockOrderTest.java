package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasResourceLifecycle;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionResourcePinRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasResourceRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 撤销停止的行锁顺序必须与 PostgreSQL {@code order by canvas_id, id} 的 UUID 顺序一致。 */
class CanvasFunctionRunTransactionsLockOrderTest {

  private static final UUID CANVAS = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
  private static final UUID LOW_NODE = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID HIGH_NODE = UUID.fromString("ffffffff-0000-0000-0000-000000000002");
  private static final UUID REQUEST = UUID.fromString("00000000-0000-0000-0000-000000000101");

  @Test
  void stopRevokedRunsLocksNodesInDatabaseUuidOrder() {
    PostgresqlCanvasStore canvasStore = mock(PostgresqlCanvasStore.class);
    PostgresqlCanvasFunctionRunRepository runRepository =
        mock(PostgresqlCanvasFunctionRunRepository.class);
    @SuppressWarnings("unchecked")
    ObjectProvider<PluginPromptTasks> promptTasks = mock(ObjectProvider.class);
    CanvasFunctionRunTransactions transactions =
        new CanvasFunctionRunTransactions(
            canvasStore,
            mock(PostgresqlCanvasResourceRepository.class),
            runRepository,
            mock(PostgresqlCanvasFunctionResourcePinRepository.class),
            mock(PluginCanvasFunctionCatalogSource.class),
            mock(CanvasFunctionArgsCodec.class),
            mock(CanvasFunctionRunStateCodec.class),
            mock(CanvasResourceLifecycle.class),
            mock(PlatformCanvasFunctionBlobAccess.class),
            Clock.systemUTC(),
            mock(SpaceAccess.class),
            mock(StudioUserLock.class),
            promptTasks);

    when(canvasStore.lockDocument(CANVAS)).thenReturn(Optional.of(mock(CanvasDocument.class)));
    when(canvasStore.lockNode(any(), any())).thenReturn(Optional.of(mock(NodeRecord.class)));
    when(runRepository.findByNodeIdForUpdate(LOW_NODE)).thenReturn(Optional.empty());
    when(runRepository.findByNodeIdForUpdate(HIGH_NODE)).thenReturn(Optional.empty());

    List<CanvasFunctionRunTransactions.RunTarget> stopped =
        transactions.stopRevokedRuns(
            List.of(
                new CanvasFunctionRunTransactions.RunTarget(CANVAS, HIGH_NODE, REQUEST),
                new CanvasFunctionRunTransactions.RunTarget(CANVAS, LOW_NODE, REQUEST)),
            Map.of(),
            Set::of,
            null);

    assertTrue(stopped.isEmpty());
    InOrder order = inOrder(canvasStore);
    order.verify(canvasStore).lockDocument(CANVAS);
    order.verify(canvasStore).lockNode(CANVAS, LOW_NODE);
    order.verify(canvasStore).lockNode(CANVAS, HIGH_NODE);
    order.verifyNoMoreInteractions();
  }
}
