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
 * <p>preflight 物化附件时替换持久化 payload，同时保持原 {@code idempotencyKey} 与 {@code
 * requestHash}，使相同原始请求的重试仍能命中幂等重放。
 */
public record NewThreadCommand(
    ThreadCommandPayload payload, UUID idempotencyKey, String requestHash) {

  public NewThreadCommand {
    payload = Objects.requireNonNull(payload, "payload");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    requestHash = Sha256.requireHex(requestHash, "requestHash");
  }
}
