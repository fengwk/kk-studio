package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.SHA256_LOWER_PATTERN;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireAbsoluteCwd;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireBoundedMessage;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireCapabilityId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireInt64;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonObject;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePattern;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ControlProtocolInvocationChecks {

  private ControlProtocolInvocationChecks() {}

  static void validatePayload(Envelope envelope) {
    switch (envelope.getMessageType()) {
      case INVOKE -> {
        requirePayload(envelope, Envelope.PayloadCase.INVOKE, "INVOKE");
        validateInvoke(envelope.getInvoke());
      }
      case EXECUTION_CALL -> {
        requirePayload(envelope, Envelope.PayloadCase.EXECUTION_CALL, "EXECUTION_CALL");
        validateExecutionCall(envelope.getExecutionCall());
      }
      case EXECUTION_RESULT -> {
        requirePayload(envelope, Envelope.PayloadCase.EXECUTION_RESULT, "EXECUTION_RESULT");
        validateExecutionResult(envelope.getExecutionResult());
      }
      case STARTED -> {
        requirePayload(envelope, Envelope.PayloadCase.STARTED, "STARTED");
        validateStarted(envelope.getStarted());
      }
      case PROGRESS -> {
        requirePayload(envelope, Envelope.PayloadCase.PROGRESS, "PROGRESS");
        ControlProtocolTransferChecks.validateResult(
            envelope.getProgress().getResult(),
            envelope.getProgress().hasResult(),
            "progress",
            false);
      }
      case COMPLETED -> {
        requirePayload(envelope, Envelope.PayloadCase.COMPLETED, "COMPLETED");
        ControlProtocolTransferChecks.validateResult(
            envelope.getCompleted().getResult(),
            envelope.getCompleted().hasResult(),
            "completed",
            true);
      }
      case FAILED -> {
        requirePayload(envelope, Envelope.PayloadCase.FAILED, "FAILED");
        requireBoundedMessage(
            envelope.getFailed().hasMessage(), envelope.getFailed().getMessage(), "failed.message");
      }
      case CANCEL -> requirePayload(envelope, Envelope.PayloadCase.CANCEL, "CANCEL");
      case CANCELLED -> {
        requirePayload(envelope, Envelope.PayloadCase.CANCELLED, "CANCELLED");
        requireBoundedMessage(
            envelope.getCancelled().hasReason(),
            envelope.getCancelled().getReason(),
            "cancelled.reason");
      }
      case RECOVER -> requirePayload(envelope, Envelope.PayloadCase.RECOVER, "RECOVER");
      case RECOVER_NOT_FOUND -> {
        requirePayload(envelope, Envelope.PayloadCase.RECOVER_NOT_FOUND, "RECOVER_NOT_FOUND");
      }
      case EXECUTION_EXITED -> {
        requirePayload(envelope, Envelope.PayloadCase.EXECUTION_EXITED, "EXECUTION_EXITED");
      }
      case EXECUTION_EXIT_ACK -> {
        requirePayload(envelope, Envelope.PayloadCase.EXECUTION_EXIT_ACK, "EXECUTION_EXIT_ACK");
      }
      default -> throw new ControlProtocolException(
          "unsupported messageType: " + envelope.getMessageType());
    }
  }

  private static void validateInvoke(Invoke invoke) {
    String capabilityId =
        requireText(
            invoke.hasCapabilityId(),
            invoke.getCapabilityId(),
            "invoke.capabilityId",
            EnvironmentCapabilityId.MAX_LENGTH,
            true);
    requireCapabilityId(capabilityId);
    requireJsonObject(
        invoke.hasArgumentsJson(),
        invoke.getArgumentsJson(),
        "invoke.argumentsJson",
        ControlFraming.MAX_MESSAGE_BYTES);
    requireInt64(
        invoke.hasTimeoutMillis(),
        invoke.getTimeoutMillis(),
        "invoke.timeoutMillis",
        0,
        DaemonUpdateProgress.MAX_SAFE_BYTE_COUNT);
    requireInt64(
        invoke.hasMaxOutputBytes(),
        invoke.getMaxOutputBytes(),
        "invoke.maxOutputBytes",
        1,
        DaemonUpdateProgress.MAX_SAFE_BYTE_COUNT);
    if (!invoke.hasImageInputTier()) {
      throw new ControlProtocolException("invoke.imageInputTier is required");
    }
    if (invoke.getImageInputTier() == ImageInputTier.IMAGE_INPUT_TIER_UNSPECIFIED
        || invoke.getImageInputTier() == ImageInputTier.UNRECOGNIZED) {
      throw new ControlProtocolException("invoke.imageInputTier must be a supported image tier");
    }
    if (invoke.hasExpectedFile()) {
      validateExpectedFile(capabilityId, invoke.getExpectedFile());
    }
    if (invoke.hasExecution()) {
      if (!"process.exec".equals(capabilityId)) {
        throw new ControlProtocolException("invoke.execution is only valid for process.exec");
      }
      validateExecutionIdentity(invoke.getExecution(), "invoke.execution");
    }
  }

  private static void validateExecutionIdentity(ExecutionIdentity execution, String path) {
    requirePositiveId(true, execution.getExecutionId(), path + ".executionId");
    requirePositiveId(true, execution.getControlId(), path + ".controlId");
    requireAbsoluteCwd(execution.getCwd(), path + ".cwd");
  }

  private static void validateExecutionCall(ExecutionCall call) {
    validateExecutionIdentity(call.getExecution(), "executionCall.execution");
    requireText(true, call.getOperation(), "executionCall.operation", 128, true);
    if (call.hasPluginTransfer()) {
      var transfer = call.getPluginTransfer();
      requireUuid(true, transfer.getOperationId(), "executionCall.pluginTransfer.operationId");
      int count = call.getArgsCount();
      boolean argsValid =
          switch (transfer.getPhase()) {
            case PLUGIN_TRANSFER_RESERVE -> count >= 4 && count <= 35;
            case PLUGIN_TRANSFER_INVOKE -> count >= 3;
            case PLUGIN_TRANSFER_ABORT, PLUGIN_TRANSFER_STATUS -> count == 3;
            default -> false;
          };
      if (!"mcp.call".equals(call.getOperation())
          || !argsValid
          || !call.getArgs(0).startsWith("user:")
          || call.getArgs(0).length() == 5
          || !call.getArgs(1).equals("--tool")
          || call.getArgs(2).isBlank()) {
        throw new ControlProtocolException("executionCall.pluginTransfer is invalid");
      }
    }
    if (call.getArgsCount() > 256) {
      throw new ControlProtocolException("executionCall.args exceeds its limit");
    }
    for (int i = 0; i < call.getArgsCount(); i++) {
      String argument = call.getArgs(i);
      requireText(true, argument, "executionCall.args", 4096, false);
      boolean multiline =
          (i >= 4
                  && i % 2 == 0
                  && "mcp.call".equals(call.getOperation())
                  && call.getPluginTransfer().getPhase()
                      != PluginTransferPhase.PLUGIN_TRANSFER_RESERVE)
              || (i % 2 == 1
                  && "--message".equals(call.getArgs(i - 1))
                  && delegateMessageOperation(call.getOperation()));
      if (argument
          .codePoints()
          .anyMatch(
              c ->
                  Character.isISOControl(c)
                      && !(multiline && (c == '\r' || c == '\n' || c == '\t')))) {
        throw new ControlProtocolException("executionCall.args contains an invalid argument");
      }
    }
    if ("mcp.list".equals(call.getOperation())) {
      if (call.getArgsCount() > 1
          || (call.getArgsCount() == 1
              && (call.getArgs(0).isBlank() || call.getArgs(0).equals("user:")))) {
        throw new ControlProtocolException("invalid MCP server");
      }
    } else if ("mcp.call".equals(call.getOperation())) {
      validateMcpCall(call);
    }
    validateDelegateExecutionArguments(call.getOperation(), call.getArgsList());
  }

  private static void validateMcpCall(ExecutionCall call) {
    var args = call.getArgsList();
    if (args.size() < 3
        || !args.getFirst().startsWith("user:")
        || args.getFirst().length() == 5
        || !args.get(1).equals("--tool")
        || args.get(2).isBlank()) {
      throw new ControlProtocolException("invalid personal MCP tool");
    }
    if (call.getPluginTransfer().getPhase() == PluginTransferPhase.PLUGIN_TRANSFER_RESERVE) {
      for (String metadata : args.subList(3, args.size())) {
        requireJsonObject(true, metadata, "plugin transfer metadata", 4096 * 4);
      }
      return;
    }
    var seen = new HashMap<String, String>();
    for (int i = 3; i < args.size(); i += 2) {
      String key = args.get(i);
      if (i + 1 >= args.size()
          || !key.startsWith("--")
          || key.length() == 2
          || key.contains("=")
          || key.equals("--tool")
          || (key.equals("--args") && args.size() != 5)
          || seen.put(key, args.get(i + 1)) != null) {
        throw new ControlProtocolException("invalid MCP argument");
      }
    }
  }

  private static boolean delegateMessageOperation(String operation) {
    return "session.create".equals(operation)
        || "thread.branch".equals(operation)
        || "thread.send".equals(operation);
  }

  private static void validateDelegateExecutionArguments(String operation, List<String> args) {
    boolean known =
        switch (operation) {
          case "workspace.inspect",
              "workspace.checkpoint",
              "workspace.diff",
              "session.create",
              "thread.branch",
              "thread.send",
              "thread.stop",
              "thread.wait" -> true;
          default -> false;
        };
    if (!known) {
      return;
    }
    Map<String, String> flags = new HashMap<>();
    boolean pairs = args.size() % 2 == 0;
    if (pairs) {
      for (int i = 0; i < args.size(); i += 2) {
        String name = args.get(i);
        String value = args.get(i + 1);
        if (!name.startsWith("--")
            || name.length() <= 2
            || value.isEmpty()
            || flags.put(name, value) != null) {
          pairs = false;
          break;
        }
      }
    }
    boolean valid = pairs && validDelegateGrammar(operation, flags);
    if (!valid) {
      throw new ControlProtocolException(operation + " executionCall.args have invalid flags");
    }
  }

  private static boolean validDelegateGrammar(String operation, Map<String, String> f) {
    switch (operation) {
      case "workspace.inspect" -> {
        return f.size() == 1 && uuidFlag(f, "--thread");
      }
      case "workspace.checkpoint" -> {
        return f.size() == 2 && uuidFlag(f, "--thread") && uuidFlag(f, "--entry");
      }
      case "workspace.diff" -> {
        return f.size() == 3
            && uuidFlag(f, "--thread")
            && uuidFlag(f, "--from")
            && uuidFlag(f, "--to");
      }
      case "session.create" -> {
        String mode = f.get("--workspace-mode");
        boolean managed = "MANAGED".equals(mode);
        boolean existing = "EXISTING".equals(mode);
        boolean shape =
            (managed && f.size() == 6 && !f.containsKey("--cwd"))
                || (existing && f.size() == 7 && f.containsKey("--cwd"));
        return shape
            && f.keySet()
                .containsAll(
                    List.of(
                        "--key",
                        "--agent",
                        "--environment",
                        "--title",
                        "--message",
                        "--workspace-mode"))
            && uuidFlag(f, "--key")
            && uuidFlag(f, "--agent")
            && uuidFlag(f, "--environment")
            && nonBlank(f.get("--title"))
            && nonBlank(f.get("--message"))
            && (!existing || absoluteCwd(f.get("--cwd")));
      }
      case "thread.branch" -> {
        boolean head = f.containsKey("--head");
        boolean entry = f.containsKey("--entry");
        return f.size() == 6
            && f.keySet()
                .containsAll(List.of("--key", "--thread", "--agent", "--title", "--message"))
            && uuidFlag(f, "--key")
            && uuidFlag(f, "--thread")
            && uuidFlag(f, "--agent")
            && nonBlank(f.get("--title"))
            && nonBlank(f.get("--message"))
            && (head != entry)
            && (!head || uuidFlag(f, "--head"))
            && (!entry || uuidFlag(f, "--entry"));
      }
      case "thread.send" -> {
        boolean control = f.containsKey("--control");
        boolean head = f.containsKey("--head");
        boolean agent = f.containsKey("--agent");
        return f.keySet().containsAll(List.of("--key", "--thread", "--message"))
            && uuidFlag(f, "--key")
            && uuidFlag(f, "--thread")
            && nonBlank(f.get("--message"))
            && (!control || (f.size() == 4 && !head && !agent && uuidFlag(f, "--control")))
            && (control
                || (f.size() == 5
                    && head
                    && agent
                    && uuidFlag(f, "--head")
                    && uuidFlag(f, "--agent")));
      }
      case "thread.stop" -> {
        return f.size() == 3
            && uuidFlag(f, "--key")
            && uuidFlag(f, "--thread")
            && uuidFlag(f, "--control");
      }
      case "thread.wait" -> {
        boolean shape = f.size() == 2 || (f.size() == 3 && f.containsKey("--timeout"));
        return shape
            && uuidFlag(f, "--thread")
            && positiveInt64(f.get("--sequence"))
            && (!f.containsKey("--timeout") || waitTimeoutSeconds(f.get("--timeout")));
      }
      default -> {
        return false;
      }
    }
  }

  private static boolean uuidFlag(Map<String, String> flags, String name) {
    String value = flags.get(name);
    return value != null && Uuids.parseCanonicalOrNull(value) != null;
  }

  private static boolean nonBlank(String value) {
    return value != null && !value.isBlank();
  }

  private static boolean absoluteCwd(String value) {
    try {
      requireAbsoluteCwd(value, "cwd");
      return true;
    } catch (ControlProtocolException invalid) {
      return false;
    }
  }

  private static boolean positiveInt64(String value) {
    return !"0".equals(value) && nonNegativeInt64(value);
  }

  private static boolean waitTimeoutSeconds(String value) {
    if (!nonNegativeInt64(value)) {
      return false;
    }
    try {
      return Long.parseLong(value) <= 15;
    } catch (NumberFormatException overflow) {
      return false;
    }
  }

  private static boolean nonNegativeInt64(String value) {
    if (value == null || value.isEmpty() || (value.length() > 1 && value.charAt(0) == '0')) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    try {
      Long.parseLong(value);
      return true;
    } catch (NumberFormatException overflow) {
      return false;
    }
  }

  private static void validateExecutionResult(ExecutionResult result) {
    switch (result.getOutcomeCase()) {
      case RESULT_JSON -> requireJsonObject(
          true,
          result.getResultJson(),
          "executionResult.resultJson",
          ControlFraming.MAX_MESSAGE_BYTES);
      case ERROR_CODE -> {
        if (result.getErrorCode() == ExecutionErrorCode.EXECUTION_ERROR_CODE_UNSPECIFIED
            || result.getErrorCode() == ExecutionErrorCode.UNRECOGNIZED) {
          throw new ControlProtocolException("executionResult.errorCode is invalid");
        }
      }
      case OUTCOME_NOT_SET -> throw new ControlProtocolException(
          "executionResult.outcome is required");
    }
  }

  private static void validateExpectedFile(String capabilityId, ExpectedFile expected) {
    boolean edit = "fs.edit".equals(capabilityId);
    boolean write = "fs.write".equals(capabilityId);
    if (!edit && !write) {
      throw new ControlProtocolException(
          "invoke.expectedFile is only valid for fs.edit or fs.write");
    }
    requireText(
        expected.hasPath(),
        expected.getPath(),
        "invoke.expectedFile.path",
        Integer.MAX_VALUE,
        true);
    if (expected.hasSha256()) {
      requirePattern(
          true, expected.getSha256(), "invoke.expectedFile.sha256", SHA256_LOWER_PATTERN);
    } else if (edit) {
      throw new ControlProtocolException("invoke.expectedFile.sha256 is required for fs.edit");
    }
  }

  private static void validateStarted(Started started) {
    if (started.hasReplayed() && !started.getReplayed()) {
      throw new ControlProtocolException("started.replayed must be true when present");
    }
  }
}
