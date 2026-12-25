package fun.fengwk.kkstudio.harness.runtime.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.List;
import java.util.UUID;

/**
 * NewThreadCommand 的 requestHash 语义：构造只校验 hash 格式（不重算）；{@code withPayload} 在 payload 被物化后保留原始
 * idempotencyKey / requestHash；canonical request hash 逐字节固定。
 */
class NewThreadCommandTest {

  private static final UUID UPLOAD_ID = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
  private static final UUID BLOB_ID = UUID.fromString("00112233-4455-6677-8899-aabbccddee00");

  /** 原始请求的 canonical 摘要逐字节固定：同一 raw 请求在任何实现下都必须命中同一幂等键。 */
  @Test
  void rawRequestHashValuesAreFixedBytes() {
    assertEquals(
        "7a19540b745ed8c80fa31ceaa5528a16dc0fd4d96f7f8ec616a2e8a698791b34",
        ThreadCommandPayloadJsonCodec.requestHash(
            userPayloadWithAttachmentTier(UPLOAD_ID, ImageInputTier.P720)));
    assertEquals(
        "ad3cc9596476e25b334bc51f17519afc1fc4b93b565cfd830d5dfebf8ccb98bb",
        ThreadCommandPayloadJsonCodec.requestHash(userPayloadWithResource(BLOB_ID, "photo.png")));
    assertEquals(
        "db7757bb8c2563ed5fb21aaae55c4b139a51ea63fe2cb691ec49ff0d6d9ee601",
        ThreadCommandPayloadJsonCodec.requestHash(
            new CustomMessageCommandPayload(AgentMessage.user("compact now"))));
    assertEquals(
        "17d42f769d6fb77ffefe2d692db6dad2aa4463182007b34b2ffb6d86e922c703",
        ThreadCommandPayloadJsonCodec.requestHash(
            new SetExecutionCommandPayload(new ExecutionSelection("builtin", "{}"))));
  }

  /** preflight 把 ATTACHMENT 物化为 RESOURCE：幂等键保留，durable payload 自身 hash 与 raw 不同。 */
  @Test
  void withPayloadPreservesRawRequestHashWhilePayloadChanges() {
    UserMessageCommandPayload rawPayload = userPayloadWithAttachment();
    String rawHash = ThreadCommandPayloadJsonCodec.requestHash(rawPayload);
    NewThreadCommand raw = new NewThreadCommand(rawPayload, TestIds.id(1), rawHash);
    UserMessageCommandPayload durablePayload = userPayloadWithResource();
    NewThreadCommand durable = raw.withPayload(durablePayload);

    // idempotencyKey 与 requestHash 保持原始 raw 值。
    assertEquals(raw.idempotencyKey(), durable.idempotencyKey());
    assertEquals(raw.requestHash(), durable.requestHash());
    // payload 已替换为 durable 形态。
    assertEquals(durablePayload, durable.payload());
    // durable payload 自身的 canonical request hash 与 raw hash 不同（内容变了，幂等键不变）。
    assertNotEquals(ThreadCommandPayloadJsonCodec.requestHash(durablePayload), raw.requestHash());
  }

  /** 意图：图片输入档位是请求事实，同一 upload 的不同档位必须产生不同的原始请求 hash（幂等键不得吞掉档位差异）。 */
  @Test
  void rawRequestHashIsSensitiveToImageInputTier() {
    UUID uploadId = TestIds.id(77);
    UserMessageCommandPayload p720 = userPayloadWithAttachmentTier(uploadId, ImageInputTier.P720);
    UserMessageCommandPayload p1080 = userPayloadWithAttachmentTier(uploadId, ImageInputTier.P1080);
    UserMessageCommandPayload defaultTier = userPayloadWithAttachment(uploadId);

    String hashP720 = ThreadCommandPayloadJsonCodec.requestHash(p720);
    assertNotEquals(hashP720, ThreadCommandPayloadJsonCodec.requestHash(p1080));
    assertNotEquals(hashP720, ThreadCommandPayloadJsonCodec.requestHash(defaultTier));
    // 同一档位必须稳定：重试不会因为重新计算 hash 而被当成新请求。
    assertEquals(hashP720, ThreadCommandPayloadJsonCodec.requestHash(p720));
    assertEquals(
        hashP720,
        new NewThreadCommand(
                userPayloadWithAttachmentTier(uploadId, ImageInputTier.P720),
                TestIds.id(1),
                ThreadCommandPayloadJsonCodec.requestHash(
                    userPayloadWithAttachmentTier(uploadId, ImageInputTier.P720)))
            .requestHash());
  }

  /** 构造只严格校验 hash 格式，不重算也不要求等于 payload 自身 hash（因此可承载已物化命令）。 */
  @Test
  void canonicalConstructorValidatesOnlyHashFormat() {
    UserMessageCommandPayload durablePayload = userPayloadWithResource();
    // durable payload 携带一个与其自身 hash 不同的原始 raw hash：合法（幂等键与 payload 解耦）。
    String rawHash = ThreadCommandPayloadJsonCodec.requestHash(userPayloadWithAttachment());
    NewThreadCommand materialized = new NewThreadCommand(durablePayload, TestIds.id(1), rawHash);
    assertEquals(rawHash, materialized.requestHash());
    // 非 64 小写 hex / null 一律拒绝。
    assertThrows(
        IllegalArgumentException.class,
        () -> new NewThreadCommand(durablePayload, TestIds.id(1), "not-a-hash"));
    assertThrows(
        NullPointerException.class,
        () -> new NewThreadCommand(durablePayload, TestIds.id(1), null));
  }

  private static UserMessageCommandPayload userPayloadWithAttachment() {
    return userPayloadWithAttachment(TestIds.id(77));
  }

  private static UserMessageCommandPayload userPayloadWithAttachment(UUID uploadId) {
    return new UserMessageCommandPayload(
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                new AttachmentMessageContent(uploadId, null),
                new TextMessageContent("please summarize"))));
  }

  private static UserMessageCommandPayload userPayloadWithAttachmentTier(
      UUID uploadId, ImageInputTier tier) {
    return new UserMessageCommandPayload(
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                new AttachmentMessageContent(uploadId, tier),
                new TextMessageContent("please summarize"))));
  }

  private static UserMessageCommandPayload userPayloadWithResource() {
    return userPayloadWithResource(TestIds.id(88), "photo.png");
  }

  private static UserMessageCommandPayload userPayloadWithResource(UUID blobId, String name) {
    return new UserMessageCommandPayload(
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                ResourceMessageContent.media(blobId, name),
                new TextMessageContent("please summarize"))));
  }
}
