package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireBoundedMessage;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireDaemonVersion;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositive;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireSingleLine;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireZone;

final class ControlProtocolHostChecks {

  private ControlProtocolHostChecks() {}

  static void validatePayload(Envelope envelope) {
    switch (envelope.getMessageType()) {
      case SETTINGS -> requirePayload(envelope, Envelope.PayloadCase.SETTINGS, "SETTINGS");
      case READY -> {
        requirePayload(envelope, Envelope.PayloadCase.READY, "READY");
        validateReady(envelope.getReady());
      }
      case HEARTBEAT -> {
        requirePayload(envelope, Envelope.PayloadCase.HEARTBEAT, "HEARTBEAT");
        validateHeartbeat(envelope.getHeartbeat());
      }
      case RUNTIME_STATUS -> {
        requirePayload(envelope, Envelope.PayloadCase.RUNTIME_STATUS, "RUNTIME_STATUS");
        validateRuntimeStatus(envelope.getRuntimeStatus());
      }
      case ERROR -> {
        requirePayload(envelope, Envelope.PayloadCase.ERROR, "ERROR");
        validateError(envelope.getError());
      }
      default -> throw new ControlProtocolException(
          "unsupported messageType: " + envelope.getMessageType());
    }
  }

  private static void validateReady(Ready ready) {
    String daemonVersion =
        requireDaemonVersion(
            ready.hasDaemonVersion(), ready.getDaemonVersion(), "ready.daemonVersion");
    if (!ready.hasHostInfo()) {
      throw new ControlProtocolException("ready.hostInfo is required");
    }
    validateHostInfo(ready.getHostInfo());
    if (!ready.hasRuntimeStatus()) {
      throw new ControlProtocolException("ready.runtimeStatus is required");
    }
    RuntimeSnapshot snapshot = validateSnapshot(ready.getRuntimeStatus(), "ready.runtimeStatus");
    if (!daemonVersion.equals(snapshot.getStatus().getDaemonVersion())) {
      throw new ControlProtocolException(
          "ready.runtimeStatus.status.daemonVersion must match ready.daemonVersion");
    }
    if (!snapshot.getStatus().hasConfiguration()
        || !snapshot.getStatus().getConfiguration().hasAppliedVersion()) {
      throw new ControlProtocolException(
          "ready.runtimeStatus.status.configuration.appliedVersion is required");
    }
  }

  private static void validateHostInfo(HostInfo info) {
    if (info.getOperatingSystem() == OperatingSystem.OPERATING_SYSTEM_UNSPECIFIED
        || info.getOperatingSystem() == OperatingSystem.UNRECOGNIZED) {
      throw new ControlProtocolException("ready.hostInfo.operatingSystem is required");
    }
    if (info.getArchitecture() == Architecture.ARCHITECTURE_UNSPECIFIED
        || info.getArchitecture() == Architecture.UNRECOGNIZED) {
      throw new ControlProtocolException("ready.hostInfo.architecture is required");
    }
    requireZone(info.hasTimeZone(), info.getTimeZone(), "ready.hostInfo.timeZone");
    requireSingleLine(
        info.hasUserName(), info.getUserName(), "ready.hostInfo.userName", Integer.MAX_VALUE);
    requireSingleLine(
        info.hasHomeDirectory(),
        info.getHomeDirectory(),
        "ready.hostInfo.homeDirectory",
        Integer.MAX_VALUE);
    requireSingleLine(
        info.hasTempDirectory(),
        info.getTempDirectory(),
        "ready.hostInfo.tempDirectory",
        Integer.MAX_VALUE);
  }

  private static void validateHeartbeat(Heartbeat heartbeat) {
    if (!heartbeat.hasRuntimeStatus()) {
      throw new ControlProtocolException("heartbeat.runtimeStatus is required");
    }
    validateSnapshot(heartbeat.getRuntimeStatus(), "heartbeat.runtimeStatus");
  }

  private static void validateRuntimeStatus(RuntimeStatus status) {
    if (!status.hasRuntimeStatus()) {
      throw new ControlProtocolException("runtimeStatus.runtimeStatus is required");
    }
    validateSnapshot(status.getRuntimeStatus(), "runtimeStatus");
  }

  private static RuntimeSnapshot validateSnapshot(RuntimeSnapshot snapshot, String path) {
    requirePositive(snapshot.hasRevision(), snapshot.getRevision(), path + ".revision");
    if (!snapshot.hasStatus()) {
      throw new ControlProtocolException(path + ".status is required");
    }
    RuntimeBody body = snapshot.getStatus();
    requireDaemonVersion(
        body.hasDaemonVersion(), body.getDaemonVersion(), path + ".status.daemonVersion");
    if (body.hasUpdate()) {
      ControlProtocolUpdateChecks.validateUpdateProgress(body.getUpdate(), path + ".status.update");
    }
    if (body.hasConfiguration()) {
      ControlProtocolConfigChecks.validateConfigurationStatus(
          body.getConfiguration(), path + ".status.configuration");
    }
    return snapshot;
  }

  private static void validateError(Error error) {
    requireBoundedMessage(error.hasMessage(), error.getMessage(), "error.message");
  }
}
