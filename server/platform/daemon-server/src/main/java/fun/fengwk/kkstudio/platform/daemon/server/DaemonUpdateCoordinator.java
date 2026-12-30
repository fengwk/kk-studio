package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdatePhase;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.Update;
import fun.fengwk.kkstudio.platform.daemon.protocol.UpdateResult;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 受管更新控制面协调器：管理更新互斥窗口与更新阶段回执通知。 */
final class DaemonUpdateCoordinator {

  private final Object lock = new Object();

  private record Admission(String operationId, DaemonConnectionSession session) {}

  private final Map<EnvironmentId, Admission> updatingByEnvironment = new HashMap<>();

  void beginUpdate(
      EnvironmentId environmentId,
      String operationId,
      DaemonConnectionSession session,
      int inFlightCount) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(operationId, "operationId");
    if (operationId.isBlank()) {
      throw new IllegalArgumentException("operationId must not be blank");
    }
    synchronized (lock) {
      if (!session.isReady()) {
        throw new EnvironmentCapabilityUnavailableException(
            environmentId + " is not ready for update");
      }
      Admission existing = updatingByEnvironment.get(environmentId);
      if (existing != null) {
        if (existing.operationId().equals(operationId) && existing.session() == session) {
          return;
        }
        throw new EnvironmentCapabilityBusyException(
            "environment " + environmentId + " already has an update in progress");
      }
      if (inFlightCount > 0) {
        throw new EnvironmentCapabilityBusyException(
            "environment " + environmentId + " has " + inFlightCount + " in-flight invocations");
      }
      updatingByEnvironment.put(environmentId, new Admission(operationId, session));
    }
  }

  void endUpdate(EnvironmentId environmentId, String operationId) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(operationId, "operationId");
    synchronized (lock) {
      Admission existing = updatingByEnvironment.get(environmentId);
      if (existing != null && operationId.equals(existing.operationId())) {
        updatingByEnvironment.remove(environmentId);
      }
    }
  }

  boolean isUpdating(EnvironmentId environmentId) {
    synchronized (lock) {
      return updatingByEnvironment.containsKey(environmentId);
    }
  }

  void sendUpdate(
      EnvironmentId environmentId, DaemonConnectionSession session, DaemonUpdateCommand command) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(command, "command");
    synchronized (lock) {
      Admission updating = updatingByEnvironment.get(environmentId);
      if (updating == null || !command.operationId().equals(updating.operationId())) {
        throw new EnvironmentCapabilityBusyException(
            "environment " + environmentId + " is not in update " + command.operationId());
      }
      if (updating.session() != session || !session.isReady()) {
        throw new EnvironmentCapabilityUnavailableException(
            environmentId + " is not ready for update");
      }
    }
    Update updateMessage =
        Update.newBuilder()
            .setOperationId(command.operationId())
            .setTargetVersion(command.targetVersion())
            .build();
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.UPDATE)
            .setEnvironmentId(environmentId.value())
            .setUpdate(updateMessage)
            .build();
    DaemonOfferResult outcome = session.offerResult(envelope);
    if (outcome == DaemonOfferResult.ACCEPTED) {
      return;
    }
    if (outcome == DaemonOfferResult.BUSY) {
      throw new EnvironmentCapabilityBusyException(
          "daemon outbound queue is full for environment " + environmentId);
    }
    throw new EnvironmentCapabilityUnavailableException(environmentId + " is not ready for update");
  }

  void handleUpdateResult(
      EnvironmentId environmentId,
      UpdateResult result,
      EnvironmentUpdateListener updateListener,
      List<Runnable> deferred) {
    DaemonUpdatePhase phase =
        switch (result.getPhase()) {
          case UPDATE_ACCEPTED -> DaemonUpdatePhase.ACCEPTED;
          case UPDATE_PREPARED -> DaemonUpdatePhase.PREPARED;
          case UPDATE_FAILED -> DaemonUpdatePhase.FAILED;
          default -> throw new IllegalArgumentException(
              "unrecognized update phase: " + result.getPhase());
        };
    deferred.add(
        () -> {
          try {
            updateListener.onUpdateResult(environmentId, phase);
          } catch (RuntimeException error) {
            DaemonFailures.log(DaemonConnectionSession.class, "update result notification", error);
          }
        });
  }
}
