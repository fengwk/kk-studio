package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.common.hash.Sha256;

import java.util.Objects;
import java.util.UUID;

/**
 * Store 分配 durable sequence 之前的不可变 command request。
 *
 * <p>{@code requestHash} 是<b>原始客户端请求</b>的 canonical SHA-256（{@code
 * ThreadCommandPayloadJsonCodec#requestHash}， 作用于含 ordered contents 与 uploadId 的 raw 请求形态），由创建命令的一侧
 * 交付：构造时只严格校验 hash 格式（64 位小写 hex），<b>不重算也不要求等于当前 payload 的 hash</b>——因为 preflight 可能已把瞬时 ATTACHMENT
 * 物化为 durable RESOURCE，durable payload 自身的 canonical hash 必然与原始请求 hash 不同。
 *
 * <p>因此构造可用于承载「payload 已物化、但幂等键（{@code idempotencyKey} + {@code requestHash}）保持原始值」的命令； preflight
 * 应使用 {@link #withPayload} 替换 durable payload，以确保同 idempotencyKey 的 raw 重试仍能命中 ordered replay。下游
 * platform 的 attachment 物化逻辑应使用该方法。
 */
public record NewThreadCommand(
    ThreadCommandPayload payload, UUID idempotencyKey, String requestHash) {

  public NewThreadCommand {
    payload = Objects.requireNonNull(payload, "payload");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    requestHash = Sha256.requireHex(requestHash, "requestHash");
  }

  /**
   * 用 durable payload 重建命令，保留原始 {@code idempotencyKey} 与 {@code requestHash}。
   *
   * <p>preflight 或应用 use-case 把瞬时 ATTACHMENT 物化为 durable RESOURCE 后调用：结果命令的 payload 是 durable
   * 形态，但幂等键保持客户端原始值，因此携带原始 ATTACHMENT 的请求重试仍能按 idempotencyKey + requestHash 命中 ordered replay。
   */
  public NewThreadCommand withPayload(ThreadCommandPayload durablePayload) {
    Objects.requireNonNull(durablePayload, "durablePayload");
    return new NewThreadCommand(durablePayload, idempotencyKey, requestHash);
  }
}
