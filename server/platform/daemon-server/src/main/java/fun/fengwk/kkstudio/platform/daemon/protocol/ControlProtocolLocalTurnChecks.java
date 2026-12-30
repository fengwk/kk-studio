package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireAbsoluteCwd;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonObject;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonValue;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireSingleLine;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LOCAL_INVENTORY_DESCRIPTION_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LOCAL_INVENTORY_ITEMS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LOCAL_INVENTORY_NAME_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LOCAL_RUNTIME_PROBE_RUNTIMES;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

final class ControlProtocolLocalTurnChecks {

  private ControlProtocolLocalTurnChecks() {}

  private static final Set<String> LOCAL_INVENTORY_KINDS =
      Set.of("skills", "commands", "tools", "mcpServers", "models");

  static void validatePayload(Envelope envelope) {
    switch (envelope.getMessageType()) {
      case LOCAL_TURN_CONTROL -> {
        requirePayload(envelope, Envelope.PayloadCase.LOCAL_TURN_CONTROL, "LOCAL_TURN_CONTROL");
        validateLocalTurnControl(envelope.getLocalTurnControl());
      }
      case LOCAL_TURN_RESULT -> {
        requirePayload(envelope, Envelope.PayloadCase.LOCAL_TURN_RESULT, "LOCAL_TURN_RESULT");
        validateLocalTurnResult(envelope.getLocalTurnResult());
      }
      default -> throw new ControlProtocolException(
          "unsupported messageType: " + envelope.getMessageType());
    }
  }

  private static void validateLocalTurnControl(LocalTurnControl control) {
    requireNoUnknown(control, "localTurnControl");
    switch (control.getActionCase()) {
      case PROBE, LIST_MODELS, INVENTORY -> {
        if (control.hasRunId()) {
          throw new ControlProtocolException("localTurnControl query must not declare runId");
        }
      }
      default -> requirePositiveId(
          control.hasRunId(), control.getRunId(), "localTurnControl.runId");
    }
    requireText(true, control.getRequestId(), "localTurnControl.requestId", 128, true);
    if (control.getReceiptOnly() && !control.hasAnswer() && !control.hasSteer()) {
      throw new ControlProtocolException("localTurnControl.receiptOnly requires answer or steer");
    }
    switch (control.getActionCase()) {
      case PROBE -> {
        List<String> runtimes = control.getProbe().getRuntimesList();
        if (runtimes.size() > MAX_LOCAL_RUNTIME_PROBE_RUNTIMES) {
          throw new ControlProtocolException("localTurnControl.probe.runtimes exceeds its limit");
        }
        for (String runtime : runtimes) {
          requireText(true, runtime, "localTurnControl.probe.runtimes", 128, true);
        }
      }
      case LIST_MODELS -> {
        requireText(
            true,
            control.getListModels().getRuntime(),
            "localTurnControl.listModels.runtime",
            128,
            true);
        requireAbsoluteCwd(control.getListModels().getCwd(), "localTurnControl.listModels.cwd");
      }
      case INVENTORY -> {
        requireSingleLine(
            true, control.getInventory().getRuntime(), "localTurnControl.inventory.runtime", 128);
        requireAbsoluteCwd(control.getInventory().getCwd(), "localTurnControl.inventory.cwd");
        String kind =
            requireText(
                true,
                control.getInventory().getKind(),
                "localTurnControl.inventory.kind",
                64,
                true);
        if (!LOCAL_INVENTORY_KINDS.contains(kind)) {
          throw new ControlProtocolException("localTurnControl.inventory.kind is invalid");
        }
      }
      case START, COMPACT -> {
        LocalTurnStart start =
            control.getActionCase() == LocalTurnControl.ActionCase.START
                ? control.getStart()
                : control.getCompact();
        if (!start.hasPlan()) {
          throw new ControlProtocolException("localTurnControl.start.plan is required");
        }
        if (!start.hasAuthorization()) {
          throw new ControlProtocolException("localTurnControl.start.authorization is required");
        }
        validateLocalLaunchAuthorization(
            start.getAuthorization(), "localTurnControl.start.authorization");
      }
      case ATTACH -> {
        requireText(
            true,
            control.getAttach().getStreamEpoch(),
            "localTurnControl.attach.streamEpoch",
            128,
            false);
        if (!control.getAttach().hasAuthorization()) {
          throw new ControlProtocolException("localTurnControl.attach.authorization is required");
        }
        validateLocalLaunchAuthorization(
            control.getAttach().getAuthorization(), "localTurnControl.attach.authorization");
      }
      case ABORT -> requirePositiveId(
          true, control.getAbort().getExecutionId(), "localTurnControl.abort.executionId");
      case ANSWER -> {
        requirePositiveId(
            true, control.getAnswer().getExecutionId(), "localTurnControl.answer.executionId");
        requireText(
            true,
            control.getAnswer().getQuestionId(),
            "localTurnControl.answer.questionId",
            128,
            true);
        requireJsonValue(
            true,
            control.getAnswer().getAnswerJson(),
            "localTurnControl.answer.answerJson",
            64 * 1024);
      }
      case APPROVE -> validateLocalTurnApprove(control.getApprove());
      case STOP_JOB -> {
        if (control.getStopJob().getJobId().getBytes(StandardCharsets.UTF_8).length > 256) {
          throw new ControlProtocolException(
              "localTurnControl.stopJob.jobId exceeds its byte limit");
        }
        requirePositiveId(
            true, control.getStopJob().getExecutionId(), "localTurnControl.stopJob.executionId");
        requireText(
            true, control.getStopJob().getJobId(), "localTurnControl.stopJob.jobId", 256, true);
      }
      case STEER -> {
        requirePositiveId(
            true, control.getSteer().getExecutionId(), "localTurnControl.steer.executionId");
        requireText(
            true, control.getSteer().getInput(), "localTurnControl.steer.input", 64 * 1024, false);
      }
      case ACTION_NOT_SET -> throw new ControlProtocolException(
          "localTurnControl.action is required");
    }
  }

  private static void validateLocalTurnApprove(LocalTurnApprove approve) {
    requirePositiveId(true, approve.getExecutionId(), "localTurnControl.approve.executionId");
    String approvalId = approve.getApprovalId();
    if (approvalId.isEmpty()) {
      throw new ControlProtocolException(
          "localTurnControl.approve.approvalId must be 1..256 bytes");
    }
    ControlProtocolFields.requireUtf8Text(
        true, approvalId, "localTurnControl.approve.approvalId", 256, false);
    if (approve.getDecision() != LocalTurnApprove.Decision.ALLOW
        && approve.getDecision() != LocalTurnApprove.Decision.DENY) {
      throw new ControlProtocolException("localTurnControl.approve.decision must be ALLOW or DENY");
    }
    ControlProtocolFields.requireUtf8Text(
        true, approve.getReason(), "localTurnControl.approve.reason", 4096, false);
  }

  private static void validateLocalLaunchAuthorization(
      LocalLaunchAuthorization authorization, String path) {
    requirePositiveId(true, authorization.getExecutionId(), path + ".executionId");
    requirePositiveId(true, authorization.getControlId(), path + ".controlId");
    requireUuid(true, authorization.getDaemonInstanceId(), path + ".daemonInstanceId");
    requireUuid(true, authorization.getRouteGeneration(), path + ".routeGeneration");
    if (authorization.getIssuedAtMillis() <= 0) {
      throw new ControlProtocolException(path + ".issuedAtMillis must be positive");
    }
  }

  private static void validateLocalTurnResult(LocalTurnResult result) {
    requireNoUnknown(result, "localTurnResult");
    if (result.hasRunId()) {
      requirePositiveId(true, result.getRunId(), "localTurnResult.runId");
      if (result.hasModels() || result.hasInventory() || result.getCapabilitiesCount() > 0) {
        throw new ControlProtocolException(
            "localTurnResult must not declare runId for query result");
      }
    }
    if (result.hasExecutionId()) {
      requirePositiveId(true, result.getExecutionId(), "localTurnResult.executionId");
      if (!result.hasRunId()) {
        throw new ControlProtocolException("localTurnResult.executionId requires runId");
      }
    }
    requireText(true, result.getRequestId(), "localTurnResult.requestId", 128, true);
    if (result.getState() == LocalTurnState.UNRECOGNIZED
        || result.getHistory() == LocalTurnHistory.UNRECOGNIZED) {
      throw new ControlProtocolException("localTurnResult contains an unknown enum value");
    }
    if (Long.compareUnsigned(result.getAckedCursor(), result.getLastCursor()) > 0) {
      throw new ControlProtocolException("localTurnResult.ackedCursor must not exceed lastCursor");
    }
    if (!result.hasRunId()
        && (result.getState() != LocalTurnState.LOCAL_TURN_UNKNOWN
            || result.getHistory() != LocalTurnHistory.LOCAL_HISTORY_UNAVAILABLE
            || result.getNoStartEvidence() != LocalNoStartEvidence.LOCAL_NO_START_UNSPECIFIED
            || !result.getStreamEpoch().isEmpty()
            || result.getLastCursor() != 0
            || result.hasTerminal()
            || result.hasExit())) {
      throw new ControlProtocolException("localTurnResult requires runId for turn state");
    }
    validateNoStartEvidence(result);
    if (!result.getErrorCode().isEmpty()) {
      requireText(true, result.getErrorCode(), "localTurnResult.errorCode", 128, true);
    }
    if (result.hasModels()
        && (result.getModels().getKind() == LocalModelList.Kind.KIND_UNSPECIFIED
            || result.getModels().getKind() == LocalModelList.Kind.UNRECOGNIZED)) {
      throw new ControlProtocolException("localTurnResult.models.kind must be recognized");
    }
    if (result.hasInventory()) {
      validateLocalInventoryResult(result.getInventory());
    }
    if (!result.getControlReceiptJson().isEmpty()) {
      requireJsonObject(
          true, result.getControlReceiptJson(), "localTurnResult.controlReceiptJson", 64 * 1024);
    }
  }

  private static void validateNoStartEvidence(LocalTurnResult result) {
    boolean notStarted = result.getState() == LocalTurnState.LOCAL_TURN_NOT_STARTED;
    switch (result.getNoStartEvidence()) {
      case LOCAL_NO_START_UNSPECIFIED -> {}
      case LOCAL_NO_START_DEFINITIVE_REJECTION, LOCAL_NO_START_SEALED -> {
        if (!notStarted
            || !result.getStreamEpoch().isEmpty()
            || result.getLastCursor() != 0
            || result.hasTerminal()
            || result.hasExit()) {
          throw new ControlProtocolException("invalid localTurnResult no-start proof");
        }
      }
      case LOCAL_NO_START_PRE_PROCESS_FAILURE -> {
        if (!notStarted || !result.hasTerminal() || result.hasExit()) {
          throw new ControlProtocolException("invalid localTurnResult pre-process proof");
        }
      }
      case UNRECOGNIZED -> throw new ControlProtocolException(
          "localTurnResult.noStartEvidence must be recognized");
    }
  }

  private static void validateLocalInventoryResult(LocalInventoryResult inventory) {
    if (inventory.getKind() == LocalInventoryResult.Kind.KIND_UNSPECIFIED
        || inventory.getKind() == LocalInventoryResult.Kind.UNRECOGNIZED) {
      throw new ControlProtocolException("localTurnResult.inventory.kind must be recognized");
    }
    if (inventory.getItemsCount() > MAX_LOCAL_INVENTORY_ITEMS) {
      throw new ControlProtocolException(
          "localTurnResult.inventory.items exceeds " + MAX_LOCAL_INVENTORY_ITEMS + " items");
    }
    if (inventory.getKind() != LocalInventoryResult.Kind.OK && inventory.getItemsCount() != 0) {
      throw new ControlProtocolException("localTurnResult.inventory.items must be empty unless ok");
    }
    for (int index = 0; index < inventory.getItemsCount(); index++) {
      LocalInventoryItem item = inventory.getItems(index);
      String path = "localTurnResult.inventory.items[" + index + "]";
      requireInventoryLabel(item.getName(), path + ".name", true, MAX_LOCAL_INVENTORY_NAME_CHARS);
      if (!item.getDescription().isEmpty()) {
        requireInventoryLabel(
            item.getDescription(),
            path + ".description",
            false,
            MAX_LOCAL_INVENTORY_DESCRIPTION_CHARS);
      }
    }
  }

  private static void requireInventoryLabel(
      String value, String name, boolean required, int maxCodePoints) {
    if (required && value.isBlank()) {
      throw new ControlProtocolException(name + " must not be blank");
    }
    if (value.codePointCount(0, value.length()) > maxCodePoints) {
      throw new ControlProtocolException(name + " exceeds " + maxCodePoints + " characters");
    }
    if (!value.isEmpty()
        && (!value.equals(value.strip()) || value.codePoints().anyMatch(Character::isISOControl))) {
      throw new ControlProtocolException(name + " must be a single-line label");
    }
  }
}
