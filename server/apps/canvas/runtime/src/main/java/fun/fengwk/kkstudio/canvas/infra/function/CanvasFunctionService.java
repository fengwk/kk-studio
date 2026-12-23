package fun.fengwk.kkstudio.canvas.infra.function;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.Objects;
import java.util.UUID;

/** Function run API orchestration：短事务优先，adapter cancel 仅 best effort。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CanvasFunctionService {

  private final PostgresqlCanvasStore canvasStore;
  private final PostgresqlCanvasFunctionRunRepository runRepository;
  private final CanvasFunctionRunTransactions transactions;
  private final PluginCanvasFunctionCatalogSource catalogSource;
  private final CanvasFunctionRunStateCodec stateCodec;

  public CanvasFunctionRun start(
      UUID canvasId,
      UUID nodeId,
      String requestId,
      CanvasFunctionVersion expectedVersion,
      StudioPrincipal principal) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(expectedVersion, "expectedVersion");
    CanvasFunctionStartResult result =
        transactions.start(canvasId, nodeId, requestId, expectedVersion, principal);
    return result.run();
  }

  public CanvasFunctionRun get(UUID canvasId, UUID nodeId) {
    requireNode(canvasId, nodeId);
    return runRepository
        .findByNodeId(nodeId)
        .orElseThrow(() -> notFound("Canvas Function run not found"));
  }

  public CanvasFunctionRun cancel(
      UUID canvasId, UUID nodeId, String requestId, StudioPrincipal principal) {
    CanvasFunctionRun result = transactions.cancel(canvasId, nodeId, requestId, principal);
    if (result.status() == CanvasFunctionRunStatus.CANCELLED) {
      bestEffortAdapterCancel(result);
    }
    return result;
  }

  public CanvasFunctionRun resolve(
      UUID canvasId,
      UUID nodeId,
      String requestId,
      CanvasFunctionUnknownResolution resolution,
      String verification,
      StudioPrincipal principal) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    CanvasFunctionRun result =
        transactions.resolve(canvasId, nodeId, requestId, resolution, verification, principal);
    log.info(
        "Canvas Function Run resolved canvasId={} nodeId={} requestId={} actorId={} resolverId={} resolution={}",
        canvasId,
        nodeId,
        result.requestId(),
        result.actorUserId(),
        principal.userId(),
        resolution);
    if (result.status() == CanvasFunctionRunStatus.CANCELLED
        && result.actorUserId().equals(principal.userId())) {
      bestEffortAdapterCancel(result);
    }
    return result;
  }

  /** best-effort 取消：交给当前目录中同名函数的 adapter；外部任务可能已提交，取消不要求定义未变。 */
  private void bestEffortAdapterCancel(CanvasFunctionRun run) {
    try {
      CanvasFunctionFrozenRun frozen = stateCodec.decode(run.stateJson());
      if (!transactions.actorEligible(frozen.canvasId(), run)) {
        return;
      }
      try (PluginCanvasFunctionCatalogSource.Lease lease =
          catalogSource.acquire(run.actorUserId(), frozen.binding().pluginId())) {
        lease
            .catalog()
            .find(frozen.binding().definition().name())
            .filter(entry -> frozen.binding().samePluginConfiguration(lease.bind(entry)))
            .ifPresent(registered -> registered.adapter().cancel(frozen));
      }
    } catch (RuntimeException error) {
      log.warn(
          "Canvas Function adapter cancel hook failed nodeId={} requestId={} type={}",
          run.nodeId(),
          run.requestId(),
          error.getClass().getSimpleName());
    }
  }

  private void requireNode(UUID canvasId, UUID nodeId) {
    if (canvasStore.findNode(canvasId, nodeId).isEmpty()) {
      throw notFound("Canvas Function node not found");
    }
  }

  private static DomainException notFound(String message) {
    return DomainException.notFound("canvas_function_run", message);
  }
}
