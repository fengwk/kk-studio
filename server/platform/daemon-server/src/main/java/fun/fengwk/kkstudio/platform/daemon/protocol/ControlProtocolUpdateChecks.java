package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.MAX_RESULT_MESSAGE_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireDaemonVersion;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireInt64;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;

import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;

final class ControlProtocolUpdateChecks {

  private ControlProtocolUpdateChecks() {}

  static void validatePayload(Envelope envelope) {
    switch (envelope.getMessageType()) {
      case UPDATE -> {
        requirePayload(envelope, Envelope.PayloadCase.UPDATE, "UPDATE");
        validateUpdate(envelope.getUpdate());
      }
      case UPDATE_RESULT -> {
        requirePayload(envelope, Envelope.PayloadCase.UPDATE_RESULT, "UPDATE_RESULT");
        validateUpdateResult(envelope.getUpdateResult());
      }
      default -> throw new ControlProtocolException(
          "unsupported messageType: " + envelope.getMessageType());
    }
  }

  /** 更新指令：operationId 必须是规范 UUID，targetVersion 为合法的 daemon 版本。 */
  private static void validateUpdate(Update update) {
    requireNoUnknown(update, "update");
    String operationId =
        requireText(
            update.hasOperationId(), update.getOperationId(), "update.operationId", 36, true);
    try {
      DaemonUpdateCommand.validateOperationId(operationId);
    } catch (IllegalArgumentException error) {
      throw new ControlProtocolException(error.getMessage(), error);
    }
    requireDaemonVersion(
        update.hasTargetVersion(), update.getTargetVersion(), "update.targetVersion");
  }

  private static void validateUpdateResult(UpdateResult result) {
    requireText(
        result.hasOperationId(), result.getOperationId(), "updateResult.operationId", 256, true);
    if (result.getPhase() == UpdatePhase.UPDATE_PHASE_UNSPECIFIED
        || result.getPhase() == UpdatePhase.UNRECOGNIZED) {
      throw new ControlProtocolException("updateResult.phase is required");
    }
    if (result.hasMessage()) {
      requireText(
          true, result.getMessage(), "updateResult.message", MAX_RESULT_MESSAGE_CHARS, true);
      if (result.getMessage().codePoints().anyMatch(Character::isISOControl)) {
        throw new ControlProtocolException(
            "updateResult.message must not contain control characters");
      }
    }
  }

  static void validateUpdateProgress(UpdateProgress update, String path) {
    requireDaemonVersion(
        update.hasTargetVersion(), update.getTargetVersion(), path + ".targetVersion");
    requireInt64(
        update.hasDownloadedBytes(),
        update.getDownloadedBytes(),
        path + ".downloadedBytes",
        0,
        DaemonUpdateProgress.MAX_SAFE_BYTE_COUNT);
    if (update.hasTotalBytes()) {
      requireInt64(
          true,
          update.getTotalBytes(),
          path + ".totalBytes",
          update.getDownloadedBytes(),
          DaemonUpdateProgress.MAX_SAFE_BYTE_COUNT);
    }
  }
}
