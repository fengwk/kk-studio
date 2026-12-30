package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;

import java.util.Set;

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

  /** P2P 网络配置的 STUN 地址数量与单条 UTF-8 字节上限，与 Daemon 保持一致。 */
  public static final int MAX_STUN_URLS = 16;

  public static final int MAX_STUN_URL_BYTES = 512;

  /** P2P 失败原因的 UTF-8 字节上限，与 Daemon 保持一致。 */
  public static final int MAX_P2P_FAILURE_BYTES = 256;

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

  private static final Set<MessageType> UUID_INVOCATION =
      Set.of(
          MessageType.EXECUTION_CALL,
          MessageType.EXECUTION_RESULT,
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
      case SETTINGS, READY, HEARTBEAT, RUNTIME_STATUS, ERROR -> ControlProtocolHostChecks
          .validatePayload(envelope);
      case ENVIRONMENT_CONFIG,
          CAPABILITY_CONFIG,
          CAPABILITY_CONFIG_RESULT -> ControlProtocolConfigChecks.validatePayload(envelope);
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
          EXECUTION_EXIT_ACK -> ControlProtocolInvocationChecks.validatePayload(envelope);
      case RESOURCE_UPLOAD_REQUEST,
          RESOURCE_UPLOAD_TICKET,
          RESOURCE_UPLOAD_COMMIT -> ControlProtocolTransferChecks.validatePayload(
          envelope, messageType);
      case TEMP_PUBLICATION, TEMP_PUBLICATION_RESULT -> TempPublicationChecks.validate(envelope);
      case ENV_OPERATION_RECEIPT_QUERY, ENV_OPERATION_RECEIPT_RESULT -> EnvOperationReceiptChecks
          .validate(envelope);
      case P2P_SIGNAL -> ControlProtocolP2pChecks.validateSignal(envelope);
      case GRANT_UPDATE -> ControlProtocolGrantChecks.validateUpdate(envelope);
      case GRANT_ACK -> ControlProtocolGrantChecks.validateAck(envelope);
      case UPDATE, UPDATE_RESULT -> ControlProtocolUpdateChecks.validatePayload(envelope);
      case IDE_COMMAND, IDE_RESULT -> ControlProtocolIdeChecks.validatePayload(
          envelope, messageType);
      case LOCAL_TURN_CONTROL, LOCAL_TURN_RESULT -> ControlProtocolLocalTurnChecks.validatePayload(
          envelope);
      default -> throw new ControlProtocolException("unsupported messageType: " + messageType);
    }
    return envelope;
  }

  private static void validateScope(Envelope envelope, MessageType messageType) {
    if (BOUND.contains(messageType)) {
      requirePositiveId(envelope.hasEnvironmentId(), envelope.getEnvironmentId(), "environmentId");
    } else if (envelope.hasEnvironmentId()) {
      requirePositiveId(true, envelope.getEnvironmentId(), "environmentId");
    }
    if (NO_INVOCATION.contains(messageType) && envelope.hasInvocationId()) {
      throw new ControlProtocolException(messageType + " must not declare invocationId");
    }
    if (INVOCATION.contains(messageType) || envelope.hasInvocationId()) {
      if (!envelope.hasInvocationId() || envelope.getInvocationId().isEmpty()) {
        throw new ControlProtocolException("invocationId is required");
      }
      String invocationId = envelope.getInvocationId();
      if (UUID_INVOCATION.contains(messageType)) {
        requireUuid(envelope.hasInvocationId(), invocationId, "invocationId");
      } else if (messageType == MessageType.INVOKE && envelope.getInvoke().hasExecution()) {
        if (parseInvocationNumber(invocationId)
            != envelope.getInvoke().getExecution().getExecutionId()) {
          throw new ControlProtocolException(
              "invocationId must match invoke.execution.executionId");
        }
      } else if (Uuids.parseCanonicalOrNull(invocationId) == null) {
        parseInvocationNumber(invocationId);
      }
    }
  }

  private static long parseInvocationNumber(String value) {
    try {
      return DecimalLongs.parsePositive(value, "invocationId");
    } catch (IllegalArgumentException error) {
      throw new ControlProtocolException(
          "invocationId must be a canonical positive decimal", error);
    }
  }
}
