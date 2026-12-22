package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.SHA256_LOWER_PATTERN;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireBoundedMessage;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireCapabilityId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireDaemonVersion;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireHttpOrigin;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireInt64;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonObject;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonValue;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePattern;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositive;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireSingleLine;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireZone;

import com.google.protobuf.InvalidProtocolBufferException;

import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateResult;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 控制协议的应用层语义校验。
 *
 * <p>编解码与领域映射见 {@link ControlProtocolCodec}；本类只补 proto3 无法表达的契约：消息类型与 payload
 * 一致性、scope、必填、枚举未指定值、安全整数、UUID/SHA/媒体类型、UTF-8 字节上限、既有 granular limits 以及递归未知字段。嵌入 JSON
 * 只做严格文本校验，绝不重新序列化。
 *
 * <p>{@code ENVIRONMENT_CONFIG} 只承载基础 bash/proxy 设置；capability-owned 配置以版本化不透明 bytes
 * 通过单独消息传输。基础字段限额与 platform/runtime codec 共享本类常量，保证“能保存的基础设置一定能下发”。
 */
public final class ControlProtocolValidator {

  /** Daemon 配置中代理与 MCP URL 的字符上限。 */
  public static final int MAX_CONFIG_URL_CHARS = 2048;

  /** LocalAgent 可同时运行的会话数上限。 */
  public static final int MAX_LOCAL_AGENT_CONCURRENT_SESSIONS = 128;

  /** 单次 Local runtime 探测的 runtime 数量上限。 */
  public static final int MAX_LOCAL_RUNTIME_PROBE_RUNTIMES = LocalRuntimeIds.ALL.size();

  /** Skills 管理请求 JSON 的 UTF-8 字节上限。 */
  public static final int MAX_SKILLS_REQUEST_BYTES = 1024 * 1024;

  /** Skills 管理结果 JSON 的 UTF-8 字节上限。 */
  public static final int MAX_SKILLS_RESULT_BYTES = 2 * 1024 * 1024;

  /** 卡片 Daemon 配置中 {@code bashExecutable} 的字符上限。 */
  public static final int MAX_BASH_EXECUTABLE_CHARS = 4096;

  /** 卡片 Daemon 配置中 LSP server id 的字符上限。 */
  public static final int MAX_LSP_SERVER_ID_CHARS = 256;

  /** 卡片 Daemon 配置中 LSP 单个列表项的字符上限。 */
  public static final int MAX_LSP_ITEM_CHARS = 4096;

  public static final int MAX_MCP_SERVERS = 128;
  public static final int MAX_MCP_COMMAND_PARTS = 128;
  public static final int MAX_MCP_SECRET_ENTRIES = 64;
  public static final int MAX_MCP_SECRET_KEY_CHARS = 256;
  public static final int MAX_LSP_ENV_ENTRIES = 64;
  public static final int MAX_LSP_ENV_KEY_CHARS = 256;
  public static final int MAX_LSP_ENV_VALUE_CHARS = 4096;
  public static final int MAX_MCP_TIMEOUT_SECONDS = 3600;
  public static final int MAX_MCP_CWD_CHARS = 4096;
  public static final int MAX_MCP_TOOL_NAMES = 128;
  public static final int MAX_MCP_TOOL_NAME_CHARS = 256;
  public static final int MAX_LOCAL_INVENTORY_ITEMS = 256;
  public static final int MAX_LOCAL_INVENTORY_NAME_CHARS = 256;
  public static final int MAX_LOCAL_INVENTORY_DESCRIPTION_CHARS = 512;

  private static final Pattern LSP_ENV_KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:[\\\\/].*");
  private static final Pattern CONFIG_ERROR_CODE_PATTERN =
      Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");
  private static final Pattern SKILLS_ERROR_CODE_PATTERN =
      Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");
  private static final int MAX_SKILLS_ERROR_MESSAGE_CHARS = 2048;

  private static final Set<String> LOCAL_INVENTORY_KINDS =
      Set.of("skills", "commands", "tools", "mcpServers", "models");

  private static final Set<MessageType> BOUND =
      Set.of(
          MessageType.SETTINGS,
          MessageType.READY,
          MessageType.HEARTBEAT,
          MessageType.RUNTIME_STATUS,
          MessageType.INVOKE,
          MessageType.EXECUTION_CALL,
          MessageType.EXECUTION_RESULT,
          MessageType.STARTED,
          MessageType.PROGRESS,
          MessageType.COMPLETED,
          MessageType.FAILED,
          MessageType.CANCEL,
          MessageType.CANCELLED,
          MessageType.RECOVER,
          MessageType.RECOVER_NOT_FOUND,
          MessageType.EXECUTION_EXITED,
          MessageType.EXECUTION_EXIT_ACK,
          MessageType.RESOURCE_UPLOAD_REQUEST,
          MessageType.RESOURCE_UPLOAD_TICKET,
          MessageType.RESOURCE_UPLOAD_COMMIT,
          MessageType.UPDATE,
          MessageType.UPDATE_RESULT,
          MessageType.IDE_COMMAND,
          MessageType.IDE_RESULT,
          MessageType.LOCAL_TURN_CONTROL,
          MessageType.LOCAL_TURN_RESULT,
          MessageType.ENVIRONMENT_CONFIG,
          MessageType.CAPABILITY_CONFIG,
          MessageType.CAPABILITY_CONFIG_RESULT,
          MessageType.TEMP_PUBLICATION,
          MessageType.TEMP_PUBLICATION_RESULT,
          MessageType.P2P_SIGNAL,
          MessageType.GRANT_UPDATE,
          MessageType.GRANT_ACK,
          MessageType.ENV_OPERATION_RECEIPT_QUERY,
          MessageType.ENV_OPERATION_RECEIPT_RESULT,
          MessageType.ERROR);

  private static final Set<MessageType> INVOCATION =
      Set.of(
          MessageType.INVOKE,
          MessageType.EXECUTION_CALL,
          MessageType.EXECUTION_RESULT,
          MessageType.STARTED,
          MessageType.PROGRESS,
          MessageType.COMPLETED,
          MessageType.FAILED,
          MessageType.CANCEL,
          MessageType.CANCELLED,
          MessageType.RECOVER,
          MessageType.RECOVER_NOT_FOUND,
          MessageType.EXECUTION_EXITED,
          MessageType.EXECUTION_EXIT_ACK,
          MessageType.RESOURCE_UPLOAD_REQUEST,
          MessageType.RESOURCE_UPLOAD_TICKET,
          MessageType.RESOURCE_UPLOAD_COMMIT,
          MessageType.IDE_COMMAND,
          MessageType.IDE_RESULT);

  private static final Set<MessageType> NO_INVOCATION =
      Set.of(
          MessageType.SETTINGS,
          MessageType.READY,
          MessageType.HEARTBEAT,
          MessageType.RUNTIME_STATUS,
          MessageType.UPDATE,
          MessageType.UPDATE_RESULT,
          MessageType.GRANT_UPDATE,
          MessageType.GRANT_ACK,
          MessageType.ENVIRONMENT_CONFIG,
          MessageType.CAPABILITY_CONFIG,
          MessageType.CAPABILITY_CONFIG_RESULT,
          MessageType.TEMP_PUBLICATION,
          MessageType.TEMP_PUBLICATION_RESULT,
          MessageType.P2P_SIGNAL,
          MessageType.ENV_OPERATION_RECEIPT_QUERY,
          MessageType.ENV_OPERATION_RECEIPT_RESULT,
          MessageType.LOCAL_TURN_CONTROL,
          MessageType.LOCAL_TURN_RESULT);

  private ControlProtocolValidator() {}

  private static void validateP2pSignal(Envelope envelope) {
    requirePayload(envelope, Envelope.PayloadCase.P2P_SIGNAL, "P2P_SIGNAL");
    P2pSignal signal = envelope.getP2PSignal();
    requireNoUnknown(signal, "p2pSignal");
    requireUuid(true, signal.getSignalId(), "p2pSignal.signalId");
    switch (signal.getDescriptionCase()) {
      case OFFER -> {
        requireSdp(signal.getOffer(), "p2pSignal.offer");
        boolean hasEnvironment = !signal.getEnvironmentId().isEmpty();
        boolean hasInstance = !signal.getDaemonInstanceId().isEmpty();
        if (hasEnvironment || hasInstance) {
          requireUuid(hasEnvironment, signal.getEnvironmentId(), "p2pSignal.environmentId");
          requireUuid(hasInstance, signal.getDaemonInstanceId(), "p2pSignal.daemonInstanceId");
          if (!signal.getPeerKey().isEmpty() || signal.hasNetwork()) {
            throw new ControlProtocolException("Invalid P2P offer direction");
          }
        } else {
          if (signal.getPeerKey().size() != 32 || !signal.hasNetwork()) {
            throw new ControlProtocolException("Invalid forwarded P2P offer");
          }
          validateP2pNetwork(signal.getNetwork());
        }
      }
      case ANSWER -> {
        requireSdp(signal.getAnswer(), "p2pSignal.answer");
        requireSignalReplyFieldsEmpty(signal);
      }
      case FAILURE -> {
        requireText(true, signal.getFailure(), "p2pSignal.failure", 64, true);
        requireSignalReplyFieldsEmpty(signal);
      }
      case DESCRIPTION_NOT_SET -> throw new ControlProtocolException(
          "P2P signal description is required");
    }
  }

  private static void validateP2pNetwork(P2pNetwork network) {
    if (network.getDaemonUdpPort() < 0
        || network.getDaemonUdpPort() > 65535
        || network.getStunUrlsCount() > 16) {
      throw new ControlProtocolException("Invalid P2P network settings");
    }
    for (String url : network.getStunUrlsList()) {
      requireText(true, url, "p2pSignal.network.stunUrl", 2048, true);
    }
  }

  private static void requireSignalReplyFieldsEmpty(P2pSignal signal) {
    if (!signal.getEnvironmentId().isEmpty()
        || !signal.getDaemonInstanceId().isEmpty()
        || !signal.getPeerKey().isEmpty()
        || signal.hasNetwork()) {
      throw new ControlProtocolException("Unexpected routing fields on P2P reply");
    }
  }

  private static void requireSdp(String sdp, String path) {
    requireText(true, sdp, path, 16_384, true);
    if (sdp.getBytes(StandardCharsets.UTF_8).length > 16_384) {
      throw new ControlProtocolException(path + " exceeds its limit");
    }
  }

  /** 校验 envelope 的类型、scope、payload 一致性与全部业务必填/限额。 */
  public static Envelope validate(Envelope envelope) {
    if (envelope == null) {
      throw new ControlProtocolException("envelope must not be null");
    }
    requireNoUnknown(envelope, "envelope");
    MessageType messageType = envelope.getMessageType();
    if (messageType == MessageType.MESSAGE_TYPE_UNSPECIFIED
        || messageType == MessageType.UNRECOGNIZED) {
      throw new ControlProtocolException("messageType must be a known non-unspecified value");
    }
    validateScope(envelope, messageType);
    switch (messageType) {
      case SETTINGS,
          READY,
          HEARTBEAT,
          RUNTIME_STATUS,
          ENVIRONMENT_CONFIG,
          CAPABILITY_CONFIG,
          CAPABILITY_CONFIG_RESULT,
          ERROR -> validateHostPayload(envelope, messageType);
      case INVOKE,
          EXECUTION_CALL,
          EXECUTION_RESULT,
          STARTED,
          PROGRESS,
          COMPLETED,
          FAILED,
          CANCEL,
          CANCELLED,
          RECOVER,
          RECOVER_NOT_FOUND,
          EXECUTION_EXITED,
          EXECUTION_EXIT_ACK -> validateInvocationPayload(envelope, messageType);
      case RESOURCE_UPLOAD_REQUEST,
          RESOURCE_UPLOAD_TICKET,
          RESOURCE_UPLOAD_COMMIT -> ControlProtocolTransferChecks.validatePayload(
          envelope, messageType);
      case TEMP_PUBLICATION, TEMP_PUBLICATION_RESULT -> TempPublicationChecks.validate(envelope);
      case ENV_OPERATION_RECEIPT_QUERY, ENV_OPERATION_RECEIPT_RESULT -> EnvOperationReceiptChecks
          .validate(envelope);
      case P2P_SIGNAL -> validateP2pSignal(envelope);
      case GRANT_UPDATE -> ControlProtocolGrantChecks.validateUpdate(envelope);
      case GRANT_ACK -> ControlProtocolGrantChecks.validateAck(envelope);
      case UPDATE, UPDATE_RESULT -> validateUpdatePayload(envelope, messageType);
      case IDE_COMMAND, IDE_RESULT -> ControlProtocolIdeChecks.validatePayload(
          envelope, messageType);
      case LOCAL_TURN_CONTROL -> {
        requirePayload(envelope, Envelope.PayloadCase.LOCAL_TURN_CONTROL, "LOCAL_TURN_CONTROL");
        validateLocalTurnControl(envelope.getLocalTurnControl());
      }
      case LOCAL_TURN_RESULT -> {
        requirePayload(envelope, Envelope.PayloadCase.LOCAL_TURN_RESULT, "LOCAL_TURN_RESULT");
        validateLocalTurnResult(envelope.getLocalTurnResult());
      }
      default -> throw new ControlProtocolException("unsupported messageType: " + messageType);
    }
    return envelope;
  }

  /** Daemon 自述类消息：settings、ready、heartbeat、runtimeStatus 与环境配置。 */
  private static void validateHostPayload(Envelope envelope, MessageType messageType) {
    switch (messageType) {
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
      case ENVIRONMENT_CONFIG -> {
        requirePayload(envelope, Envelope.PayloadCase.ENVIRONMENT_CONFIG, "ENVIRONMENT_CONFIG");
        validateEnvironmentConfig(envelope.getEnvironmentConfig());
      }
      case CAPABILITY_CONFIG -> {
        requirePayload(envelope, Envelope.PayloadCase.CAPABILITY_CONFIG, "CAPABILITY_CONFIG");
        validateCapabilityConfig(envelope.getCapabilityConfig());
      }
      case CAPABILITY_CONFIG_RESULT -> {
        requirePayload(
            envelope, Envelope.PayloadCase.CAPABILITY_CONFIG_RESULT, "CAPABILITY_CONFIG_RESULT");
        validateCapabilityConfigResult(envelope.getCapabilityConfigResult());
      }
      case ERROR -> {
        requirePayload(envelope, Envelope.PayloadCase.ERROR, "ERROR");
        validateError(envelope.getError());
      }
    }
  }

  /** invocation 生命周期消息：从 invoke 到 executionExited 的每一步都绑定同一 invocationId。 */
  private static void validateInvocationPayload(Envelope envelope, MessageType messageType) {
    switch (messageType) {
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
    }
  }

  /** 更新指令与更新回执。 */
  private static void validateUpdatePayload(Envelope envelope, MessageType messageType) {
    switch (messageType) {
      case UPDATE -> {
        requirePayload(envelope, Envelope.PayloadCase.UPDATE, "UPDATE");
        validateUpdate(envelope.getUpdate());
      }
      case UPDATE_RESULT -> {
        requirePayload(envelope, Envelope.PayloadCase.UPDATE_RESULT, "UPDATE_RESULT");
        validateUpdateResult(envelope.getUpdateResult());
      }
    }
  }

  private static void validateScope(Envelope envelope, MessageType messageType) {
    if (BOUND.contains(messageType)) {
      requireUuid(envelope.hasEnvironmentId(), envelope.getEnvironmentId(), "environmentId");
    } else if (envelope.hasEnvironmentId()) {
      requireUuid(true, envelope.getEnvironmentId(), "environmentId");
    }
    if (INVOCATION.contains(messageType)) {
      requireUuid(envelope.hasInvocationId(), envelope.getInvocationId(), "invocationId");
    } else if (NO_INVOCATION.contains(messageType) && envelope.hasInvocationId()) {
      throw new ControlProtocolException(messageType + " must not declare invocationId");
    } else if (envelope.hasInvocationId()) {
      requireUuid(true, envelope.getInvocationId(), "invocationId");
    }
  }

  private static void validateLocalTurnControl(LocalTurnControl control) {
    requireNoUnknown(control, "localTurnControl");
    if (control.getActionCase() == LocalTurnControl.ActionCase.LIST_MODELS) {
      if (!control.getRunId().isEmpty()) {
        throw new ControlProtocolException("localTurnControl.listModels must not declare runId");
      }
    } else if (control.getActionCase() == LocalTurnControl.ActionCase.INVENTORY) {
      if (!control.getRunId().isEmpty()) {
        throw new ControlProtocolException("localTurnControl.inventory must not declare runId");
      }
    } else {
      requireText(true, control.getRunId(), "localTurnControl.runId", 128, true);
    }
    requireText(true, control.getRequestId(), "localTurnControl.requestId", 128, true);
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
        requireAbsoluteQueryCwd(
            control.getListModels().getCwd(), "localTurnControl.listModels.cwd");
      }
      case INVENTORY -> {
        requireSingleLine(
            true, control.getInventory().getRuntime(), "localTurnControl.inventory.runtime", 128);
        requireAbsoluteQueryCwd(control.getInventory().getCwd(), "localTurnControl.inventory.cwd");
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
      case ABORT -> requireText(
          true,
          control.getAbort().getExecutionId(),
          "localTurnControl.abort.executionId",
          128,
          true);
      case ANSWER -> {
        requireText(
            true,
            control.getAnswer().getExecutionId(),
            "localTurnControl.answer.executionId",
            128,
            true);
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
      case STOP_JOB -> {
        if (control.getStopJob().getJobId().getBytes(StandardCharsets.UTF_8).length > 256) {
          throw new ControlProtocolException(
              "localTurnControl.stopJob.jobId exceeds its byte limit");
        }
        requireText(
            true,
            control.getStopJob().getExecutionId(),
            "localTurnControl.stopJob.executionId",
            128,
            true);
        requireText(
            true, control.getStopJob().getJobId(), "localTurnControl.stopJob.jobId", 256, true);
      }
      case STEER -> {
        requireText(
            true,
            control.getSteer().getExecutionId(),
            "localTurnControl.steer.executionId",
            128,
            true);
        requireText(
            true, control.getSteer().getInput(), "localTurnControl.steer.input", 64 * 1024, false);
      }
      case NATIVE_COMMAND -> {
        requireText(
            true,
            control.getNativeCommand().getExecutionId(),
            "localTurnControl.nativeCommand.executionId",
            128,
            true);
        requireText(
            true,
            control.getNativeCommand().getName(),
            "localTurnControl.nativeCommand.name",
            128,
            true);
      }
      case SKILLS -> requireJsonObject(
          true,
          control.getSkills().getRequestJson(),
          "localTurnControl.skills.requestJson",
          MAX_SKILLS_REQUEST_BYTES);
      case ACTION_NOT_SET -> throw new ControlProtocolException(
          "localTurnControl.action is required");
    }
  }

  private static void requireAbsoluteQueryCwd(String raw, String path) {
    String cwd = requireText(true, raw, path, DaemonWorkdirSyntax.MAX_LENGTH, true);
    if (!cwd.equals(cwd.strip())
        || cwd.codePoints().anyMatch(Character::isISOControl)
        || !(cwd.startsWith("/")
            || DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
      throw new ControlProtocolException(path + " must be an absolute path");
    }
  }

  private static void validateLocalLaunchAuthorization(
      LocalLaunchAuthorization authorization, String path) {
    requireUuid(true, authorization.getExecutionId(), path + ".executionId");
    requireUuid(true, authorization.getTurnId(), path + ".turnId");
    requireUuid(true, authorization.getDaemonInstanceId(), path + ".daemonInstanceId");
    requireUuid(true, authorization.getRouteGeneration(), path + ".routeGeneration");
    if (authorization.getIssuedAtMillis() <= 0) {
      throw new ControlProtocolException(path + ".issuedAtMillis must be positive");
    }
  }

  private static void validateLocalTurnResult(LocalTurnResult result) {
    requireNoUnknown(result, "localTurnResult");
    if (result.hasModels() || result.hasInventory()) {
      if (!result.getRunId().isEmpty()) {
        throw new ControlProtocolException(
            "localTurnResult must not declare runId for query result");
      }
    } else if (!result.getRunId().isEmpty() || result.getErrorCode().isEmpty()) {
      requireText(true, result.getRunId(), "localTurnResult.runId", 128, true);
    }
    requireText(true, result.getRequestId(), "localTurnResult.requestId", 128, true);
    if (result.getState() == LocalTurnState.UNRECOGNIZED
        || result.getHistory() == LocalTurnHistory.UNRECOGNIZED) {
      throw new ControlProtocolException("localTurnResult contains an unknown enum value");
    }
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
    if (result.hasSkills()) {
      validateLocalSkillsResult(result.getSkills());
    }
    if (!result.getControlReceiptJson().isEmpty()) {
      requireJsonObject(
          true, result.getControlReceiptJson(), "localTurnResult.controlReceiptJson", 64 * 1024);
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

  private static void validateLocalSkillsResult(LocalSkillsResult result) {
    requireNoUnknown(result, "localTurnResult.skills");
    if (!result.getErrorCode().isEmpty()) {
      requirePattern(
          true,
          result.getErrorCode(),
          "localTurnResult.skills.errorCode",
          SKILLS_ERROR_CODE_PATTERN);
      requireText(
          true,
          result.getErrorMessage(),
          "localTurnResult.skills.errorMessage",
          MAX_SKILLS_ERROR_MESSAGE_CHARS,
          true);
      if (!result.getResultJson().isEmpty()) {
        throw new ControlProtocolException(
            "localTurnResult.skills must not carry both resultJson and errorCode");
      }
      return;
    }
    if (!result.getErrorMessage().isEmpty()) {
      throw new ControlProtocolException("localTurnResult.skills.errorMessage requires errorCode");
    }
    requireJsonObject(
        true, result.getResultJson(), "localTurnResult.skills.resultJson", MAX_SKILLS_RESULT_BYTES);
  }

  private static void validateCapabilityConfig(CapabilityConfig config) {
    requireNoUnknown(config, "capabilityConfig");
    requireCapabilityId(config.getCapability());
    requireInt64(true, config.getVersion(), "capabilityConfig.version", 0, Long.MAX_VALUE);
    try {
      switch (config.getCapability()) {
        case "lsp" -> validateLspConfiguration(LspConfiguration.parseFrom(config.getPayload()));
        case "mcp" -> validateMcpConfiguration(McpConfiguration.parseFrom(config.getPayload()));
        default -> {
          // Other capability payloads are defined by their owning capability.
        }
      }
    } catch (InvalidProtocolBufferException error) {
      throw new ControlProtocolException("capabilityConfig.payload is invalid", error);
    }
  }

  private static void validateLspConfiguration(LspConfiguration configuration) {
    for (LspServer server : configuration.getServersList()) {
      validateEnvironment(server.getEnvMap(), "lsp.server.env");
    }
  }

  private static void validateEnvironment(Map<String, String> environment, String name) {
    if (environment.size() > MAX_LSP_ENV_ENTRIES) {
      throw new ControlProtocolException(name + " exceeds " + MAX_LSP_ENV_ENTRIES + " entries");
    }
    for (Map.Entry<String, String> entry : environment.entrySet()) {
      requirePattern(true, entry.getKey(), name + " key", LSP_ENV_KEY_PATTERN);
      requireText(true, entry.getKey(), name + " key", MAX_LSP_ENV_KEY_CHARS, true);
      String value =
          requireText(true, entry.getValue(), name + " value", MAX_LSP_ENV_VALUE_CHARS, false);
      requireNoIsoControls(value, name + " value");
    }
  }

  private static void validateMcpConfiguration(McpConfiguration configuration) {
    for (McpServer server : configuration.getServersList()) {
      int timeoutSeconds = server.getTimeoutSeconds();
      if (timeoutSeconds < 0 || timeoutSeconds > MAX_MCP_TIMEOUT_SECONDS) {
        throw new ControlProtocolException(
            "mcp.server.timeoutSeconds must be 0 or in 1.." + MAX_MCP_TIMEOUT_SECONDS);
      }
      validateToolNames(server.getIncludeToolsList(), "mcp.server.includeTools");
      validateToolNames(server.getExcludeToolsList(), "mcp.server.excludeTools");
      if (server.hasStdio() && !server.getStdio().getCwd().isEmpty()) {
        String cwd =
            requireText(
                true, server.getStdio().getCwd(), "mcp.server.stdio.cwd", MAX_MCP_CWD_CHARS, true);
        requireNoIsoControls(cwd, "mcp.server.stdio.cwd");
        if (!(cwd.equals("~") || cwd.startsWith("~/") || isAbsolutePath(cwd))) {
          throw new ControlProtocolException("mcp.server.stdio.cwd must be absolute, ~, or ~/...");
        }
      }
    }
  }

  private static void validateToolNames(List<String> names, String name) {
    if (names.size() > MAX_MCP_TOOL_NAMES) {
      throw new ControlProtocolException(name + " exceeds " + MAX_MCP_TOOL_NAMES + " items");
    }
    Set<String> uniqueNames = new HashSet<>();
    for (String item : names) {
      requireText(true, item, name, MAX_MCP_TOOL_NAME_CHARS, true);
      requireNoIsoControls(item, name);
      if (!uniqueNames.add(item)) {
        throw new ControlProtocolException(name + " must not contain duplicate names");
      }
    }
  }

  private static boolean isAbsolutePath(String path) {
    return path.startsWith("/")
        || WINDOWS_DRIVE_PREFIX.matcher(path).matches()
        || path.startsWith("\\\\");
  }

  private static void requireNoIsoControls(String value, String name) {
    if (value.codePoints().anyMatch(Character::isISOControl)
        || value.indexOf('\u2028') >= 0
        || value.indexOf('\u2029') >= 0) {
      throw new ControlProtocolException(name + " must not contain control characters");
    }
  }

  private static void validateCapabilityConfigResult(CapabilityConfigResult result) {
    requireNoUnknown(result, "capabilityConfigResult");
    requireCapabilityId(result.getCapability());
    requireInt64(true, result.getVersion(), "capabilityConfigResult.version", 0, Long.MAX_VALUE);
    if (!result.getCode().isEmpty()) {
      requirePattern(
          true, result.getCode(), "capabilityConfigResult.code", CONFIG_ERROR_CODE_PATTERN);
      if (!result.getField().isEmpty()) {
        requireSingleLine(true, result.getField(), "capabilityConfigResult.field", 256);
      }
    } else if (!result.getField().isEmpty()) {
      throw new ControlProtocolException("capabilityConfigResult.field requires an error code");
    }
  }

  private static void validateEnvironmentConfig(EnvironmentConfig environmentConfig) {
    requireInt64(
        environmentConfig.hasVersion(),
        environmentConfig.getVersion(),
        "environmentConfig.version",
        0,
        Long.MAX_VALUE);
    if (!environmentConfig.hasConfig()) {
      throw new ControlProtocolException("environmentConfig.config is required");
    }
    validateDaemonConfiguration(environmentConfig.getConfig(), "environmentConfig.config");
  }

  private static void validateDaemonConfiguration(DaemonConfiguration config, String path) {
    if (config.hasBashExecutable()) {
      requireSingleLine(
          true, config.getBashExecutable(), path + ".bashExecutable", MAX_BASH_EXECUTABLE_CHARS);
    }
    if (config.hasProxyUrl()) {
      requireHttpOrigin(
          requireText(true, config.getProxyUrl(), path + ".proxyUrl", MAX_CONFIG_URL_CHARS, true),
          path + ".proxyUrl",
          true);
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
      validateUpdateProgress(body.getUpdate(), path + ".status.update");
    }
    if (body.hasConfiguration()) {
      validateConfigurationStatus(body.getConfiguration(), path + ".status.configuration");
    }
    return snapshot;
  }

  private static void validateConfigurationStatus(ConfigurationStatus configuration, String path) {
    if (configuration.hasAppliedVersion()) {
      requireInt64(
          true, configuration.getAppliedVersion(), path + ".appliedVersion", 0, Long.MAX_VALUE);
    }
    if (configuration.hasProxyUrl()) {
      if (!configuration.hasAppliedVersion()) {
        throw new ControlProtocolException(path + ".proxyUrl requires appliedVersion");
      }
      requireHttpOrigin(
          requireText(true, configuration.getProxyUrl(), path + ".proxyUrl", 2048, true),
          path + ".proxyUrl",
          true);
    }
    if (configuration.hasError()) {
      ConfigurationError error = configuration.getError();
      requireInt64(
          error.hasVersion(), error.getVersion(), path + ".error.version", 0, Long.MAX_VALUE);
      String code = requireText(true, error.getCode(), path + ".error.code", 64, true);
      if (!CONFIG_ERROR_CODE_PATTERN.matcher(code).matches()) {
        throw new ControlProtocolException(
            path + ".error.code must be a stable upper-snake-case identifier");
      }
      if (error.hasField()) {
        requireSingleLine(true, error.getField(), path + ".error.field", 256);
      }
    }
  }

  private static void validateUpdateProgress(UpdateProgress update, String path) {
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
    requireUuid(true, execution.getExecutionId(), path + ".executionId");
    requireUuid(true, execution.getTurnId(), path + ".turnId");
    String cwd =
        requireText(true, execution.getCwd(), path + ".cwd", DaemonWorkdirSyntax.MAX_LENGTH, true);
    if (!cwd.equals(cwd.strip())
        || cwd.codePoints().anyMatch(Character::isISOControl)
        || !(cwd.startsWith("/")
            || DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
      throw new ControlProtocolException(path + ".cwd must be an absolute path");
    }
  }

  /** Host operations exposed by Builtin shell and managed Local turns. */
  public static final List<String> EXECUTION_OPERATIONS =
      List.of(
          "space.inspect",
          "session.history",
          "session.export",
          "env.list",
          "env.cp",
          "env.exec",
          "mcp.list",
          "mcp.call",
          "plugin.list",
          "plugin.call");

  private static void validateExecutionCall(ExecutionCall call) {
    validateExecutionIdentity(call.getExecution(), "executionCall.execution");
    if (!EXECUTION_OPERATIONS.contains(call.getOperation())) {
      throw new ControlProtocolException("executionCall.operation is not allowed");
    }
    if (call.hasPluginTransfer()) {
      var transfer = call.getPluginTransfer();
      requireUuid(true, transfer.getOperationId(), "executionCall.pluginTransfer.operationId");
      int count = call.getArgsCount();
      boolean argsValid =
          switch (transfer.getPhase()) {
            case PLUGIN_TRANSFER_RESERVE -> count >= 2 && count <= 33;
            case PLUGIN_TRANSFER_INVOKE -> count >= 1;
            case PLUGIN_TRANSFER_ABORT, PLUGIN_TRANSFER_STATUS -> count == 1;
            default -> false;
          };
      if (!"plugin.call".equals(call.getOperation())
          || !argsValid
          || call.getArgs(0).indexOf('.') <= 0
          || call.getArgs(0).endsWith(".")) {
        throw new ControlProtocolException("executionCall.pluginTransfer is invalid");
      }
    }
    if (call.getArgsCount() > 256) {
      throw new ControlProtocolException("executionCall.args exceeds its limit");
    }
    for (int i = 0; i < call.getArgsCount(); i++) {
      String argument = call.getArgs(i);
      requireText(true, argument, "executionCall.args", 4096, false);
      boolean multiline = i > 0 && "plugin.call".equals(call.getOperation());
      if (argument
          .codePoints()
          .anyMatch(
              c ->
                  Character.isISOControl(c)
                      && !(multiline && (c == '\r' || c == '\n' || c == '\t')))) {
        throw new ControlProtocolException("executionCall.args contains an invalid argument");
      }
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

  /** 更新指令：operationId 必须是规范 UUID，targetVersion 为合法的 daemon 版本。 */
  static void validateUpdate(Update update) {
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
          true,
          result.getMessage(),
          "updateResult.message",
          DaemonUpdateResult.MAX_MESSAGE_CHARS,
          true);
      if (result.getMessage().codePoints().anyMatch(Character::isISOControl)) {
        throw new ControlProtocolException(
            "updateResult.message must not contain control characters");
      }
    }
  }

  private static void validateError(Error error) {
    requireBoundedMessage(error.hasMessage(), error.getMessage(), "error.message");
  }
}
