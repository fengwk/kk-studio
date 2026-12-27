package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** 由首次关闭在状态锁内摘取，锁外按顺序释放；不持有独立生命周期标志。 */
record DaemonConnectionCleanup(
    DaemonConnectionSession session,
    boolean flush,
    CompletableFuture<EnvOperationReceiptResult> pendingReceipt,
    DaemonGrantRegistry grantRegistry,
    DaemonGrantRegistry.Sender grantSender,
    Consumer<DaemonConnectionSession> onClosed,
    DaemonLeaseStore leaseStore,
    DaemonControlChannel control,
    DaemonIdeCoordinator ideCoordinator,
    DaemonLocalTurnCoordinator localTurnCoordinator) {
  void run() {
    if (pendingReceipt != null) {
      pendingReceipt.cancel(false);
    }
    if (grantRegistry != null) {
      grantRegistry.unbind(session.environmentId(), session.daemonInstanceId(), grantSender);
    }
    onClosed.accept(session);
    Throwable leaseFailure = null;
    try {
      leaseStore.release(session.environmentId(), session.leaseToken());
    } catch (Throwable error) {
      leaseFailure = error;
    }
    Throwable closeFailure = null;
    try {
      if (flush) {
        control.closeAfterFlush();
      } else {
        control.close();
      }
    } catch (Throwable error) {
      closeFailure = error;
    }
    ideCoordinator.failPendingIdeCalls(session);
    localTurnCoordinator.failPending(session);
    DaemonCleanup.of(
            "connection cleanup lease disconnect",
            leaseFailure,
            "connection cleanup transport close",
            closeFailure,
            DaemonConnectionCleanup::logCleanupFailure)
        .throwIfFailed();
  }

  private static Throwable logCleanupFailure(
      String stage, Throwable failure, Throwable firstDiagnosticFailure) {
    try {
      DaemonFailures.log(DaemonConnectionSession.class, stage, failure);
      return firstDiagnosticFailure;
    } catch (Throwable diagnosticFailure) {
      if (firstDiagnosticFailure == null) {
        return diagnosticFailure;
      }
      if (firstDiagnosticFailure != diagnosticFailure) {
        firstDiagnosticFailure.addSuppressed(diagnosticFailure);
      }
      return firstDiagnosticFailure;
    }
  }
}
