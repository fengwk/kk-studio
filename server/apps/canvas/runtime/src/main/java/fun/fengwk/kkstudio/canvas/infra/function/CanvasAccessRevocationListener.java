package fun.fengwk.kkstudio.canvas.infra.function;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions.RunTarget;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.prompt.PluginPromptTaskService;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery.Selection;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Stops revoked Canvas Function runs (both direct actor runs and runs waiting on revoked plugin
 * prompt turns) in an independent short transaction after the primary access mutation commits. Runs
 * before Harness revocation so active prompt turns remain observable.
 */
@Component
public class CanvasAccessRevocationListener {
  private final CanvasFunctionRunTransactions canvasRuns;
  private final HarnessRevocationQuery executions;
  private final PostCommitDispatcher dispatcher;
  private final TransactionTemplate transactions;

  public CanvasAccessRevocationListener(
      CanvasFunctionRunTransactions canvasRuns,
      HarnessRevocationQuery executions,
      PostCommitDispatcher dispatcher,
      TransactionTemplate transactions) {
    this.canvasRuns = Objects.requireNonNull(canvasRuns, "canvasRuns");
    this.executions = Objects.requireNonNull(executions, "executions");
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.transactions = Objects.requireNonNull(transactions, "transactions");
  }

  @Order(30)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onAccessRevoked(PlatformAccessRevokedEvent event) {
    dispatcher.submit(
        "Canvas.onAccessRevoked",
        () -> transactions.executeWithoutResult(status -> stopRevoked(event)));
  }

  private void stopRevoked(PlatformAccessRevokedEvent event) {
    RevokedDependencies dependencies = executions.dependenciesFor(event);
    Selection selection = executions.select(dependencies);
    List<RunTarget> direct =
        dependencies.actor() == null
            ? List.of()
            : canvasRuns.findRevokedRuns(dependencies.actor(), dependencies.space());
    Set<UUID> activeRoots = selection.activeRoots();
    Map<RunTarget, UUID> derived = new HashMap<>();
    if (!activeRoots.isEmpty()) {
      for (RunTarget target : canvasRuns.findRevokedPromptRuns(selection.spaces(), activeRoots)) {
        derived.put(
            target,
            PluginPromptTaskService.taskId(
                new PluginPromptTaskOrigin(target.nodeId(), target.requestId())));
      }
    }
    List<RunTarget> stopped =
        canvasRuns.stopRevokedRuns(
            direct,
            derived,
            () -> executions.select(dependencies).activeRoots(),
            event instanceof PlatformAccessRevokedEvent.UserDisabled disabled
                ? disabled.userId()
                : null);
    canvasRuns.deleteRevokedWork(stopped);
  }
}
