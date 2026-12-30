package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class EnvOperationReceiptChecks {
  private EnvOperationReceiptChecks() {}

  static void validate(Envelope envelope) {
    var type = envelope.getMessageType();
    if (type == MessageType.ENV_OPERATION_RECEIPT_QUERY) {
      requirePayload(envelope, Envelope.PayloadCase.ENV_OPERATION_RECEIPT_QUERY, type.name());
      var query = envelope.getEnvOperationReceiptQuery();
      requireNoUnknown(query, "envOperationReceiptQuery");
      var ids = validateKeys(query.getRequestId(), query.getOperationsList());
      for (var id : query.getSettleOperationIdsList()) {
        if (!ids.remove(id)) {
          throw new ControlProtocolException("invalid or duplicate env operation settle ID");
        }
      }
    } else {
      requirePayload(envelope, Envelope.PayloadCase.ENV_OPERATION_RECEIPT_RESULT, type.name());
      var result = envelope.getEnvOperationReceiptResult();
      requireNoUnknown(result, "envOperationReceiptResult");
      var receipts = result.getReceiptsList();
      validateKeys(
          result.getRequestId(), receipts.stream().map(EnvOperationReceipt::getOperation).toList());
      for (var receipt : receipts) {
        requireNoUnknown(receipt, "envOperationReceipt");
        boolean valid =
            switch (receipt.getOutcomeCase()) {
              case EXEC -> receipt.getOperation().getKind() == EnvOperationKey.Kind.EXEC
                  && validExec(receipt.getExec());
              case COPY -> receipt.getOperation().getKind() == EnvOperationKey.Kind.COPY
                  && receipt.getCopy() != EnvOperationReceipt.CopyOutcome.UNRECOGNIZED
                  && receipt.getCopy() != EnvOperationReceipt.CopyOutcome.COPY_OUTCOME_UNSPECIFIED;
              case OUTCOME_NOT_SET -> false;
            };
        if (!valid) {
          throw new ControlProtocolException("invalid env operation receipt outcome");
        }
      }
    }
  }

  private static Set<Long> validateKeys(String request, List<EnvOperationKey> keys) {
    requireUuid(true, request, "envOperation.requestId");
    if (keys.isEmpty() || keys.size() > 32) {
      throw new ControlProtocolException("invalid env operation receipt batch size");
    }
    var seen = new HashSet<Long>();
    for (var key : keys) {
      requireNoUnknown(key, "envOperationKey");
      requirePositiveId(true, key.getOperationId(), "envOperation.operationId");
      requirePositiveId(true, key.getSourceExecutionId(), "envOperation.sourceExecutionId");
      requirePositiveId(true, key.getControlId(), "envOperation.controlId");
      if ((key.getKind() != EnvOperationKey.Kind.EXEC && key.getKind() != EnvOperationKey.Kind.COPY)
          || !seen.add(key.getOperationId())) {
        throw new ControlProtocolException("invalid or duplicate env operation key");
      }
    }
    return seen;
  }

  private static boolean validExec(ExecOutcome result) {
    requireNoUnknown(result, "execOutcome");
    return switch (result.getState()) {
      case EXITED, TERMINATED -> true;
      case RUNNING, UNKNOWN, NOT_STARTED -> !result.hasExitCode();
      default -> false;
    };
  }
}
