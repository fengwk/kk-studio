package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;

import java.time.Instant;

/** 覆盖 not-required、undecided 和 decided 三种状态的 approval 持久化 wire。 */
class ToolApprovalJsonCodecTest {

  private static final Instant REQUESTED_AT = Instant.parse("2026-08-04T00:00:00Z");
  private static final Instant DECIDED_AT = Instant.parse("2026-08-04T00:00:01.123456Z");

  private final ToolApprovalJsonCodec codec = new ToolApprovalJsonCodec();

  /** 精确 JSON 既证明每个 nullable 字段都显式，也证明时间戳保留 ISO 精度。 */
  @Test
  void roundTripsEveryApprovalStateWithExactJson() {
    ToolApproval notRequired = ToolApproval.notRequired();
    assertEquals(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null,\"decidedAt\":null}",
        codec.encode(notRequired));
    assertEquals(notRequired, codec.decode(codec.encode(notRequired)));

    ToolApproval undecided = ToolApproval.request(REQUESTED_AT, "Needs review", null);
    assertEquals(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":\"Needs review\",\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":null}",
        codec.encode(undecided));
    assertEquals(undecided, codec.decode(codec.encode(undecided)));
    assertNull(codec.decode(codec.encode(undecided)).decision());

    ToolApproval decided =
        undecided.decide(ToolApprovalDecision.ALLOWED, key(1L), id(3L), "Approved", DECIDED_AT);
    assertEquals(
        "{\"required\":true,\"decision\":\"ALLOWED\","
            + "\"decisionId\":\"00000000-0000-0000-0000-000000000001\","
            + "\"actorId\":\"3\",\"reason\":\"Approved\","
            + "\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01.123456Z\"}",
        codec.encode(decided));
    assertEquals(decided, codec.decode(codec.encode(decided)));
    assertEquals(decided, codec.decodeNode(codec.encodeNode(decided)));

    ToolEditReview review =
        new ToolEditReview(
            new ExpectedFile(
                "/srv/app.java",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
            "-old\n+new",
            null);
    ToolApproval undecidedWithReview = ToolApproval.request(REQUESTED_AT, "Review edit", review);
    assertEquals(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":\"Review edit\",\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":null,\"editReview\":{\"path\":\"/srv/app.java\","
            + "\"diff\":\"-old\\n+new\","
            + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}}",
        codec.encode(undecidedWithReview));
    assertEquals(undecidedWithReview, codec.decode(codec.encode(undecidedWithReview)));
    assertEquals(undecidedWithReview, codec.decodeNode(codec.encodeNode(undecidedWithReview)));

    ToolApproval decidedWithReview =
        undecidedWithReview.decide(
            ToolApprovalDecision.ALLOWED, key(1L), id(3L), "Approved", DECIDED_AT);
    assertEquals(
        "{\"required\":true,\"decision\":\"ALLOWED\","
            + "\"decisionId\":\"00000000-0000-0000-0000-000000000001\","
            + "\"actorId\":\"3\",\"reason\":\"Approved\","
            + "\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01.123456Z\","
            + "\"editReview\":{\"path\":\"/srv/app.java\","
            + "\"diff\":\"-old\\n+new\","
            + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}}",
        codec.encode(decidedWithReview));
    assertEquals(decidedWithReview, codec.decode(codec.encode(decidedWithReview)));
  }

  /** approval 持久化必须原样保留有损解码事实，供刷新后的审批卡片继续提示。 */
  @Test
  void persistsLossyDecodeReviewUnchanged() {
    ToolEditReview review =
        new ToolEditReview(
            new ExpectedFile(
                "/srv/app.java",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
            "-old\n+new",
            new ToolEditReview.LossyDecode("GB18030", 2));
    ToolApproval approval = ToolApproval.request(REQUESTED_AT, "Review edit", review);

    String json = codec.encode(approval);
    assertEquals(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":\"Review edit\",\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":null,\"editReview\":{\"path\":\"/srv/app.java\","
            + "\"diff\":\"-old\\n+new\","
            + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\","
            + "\"lossyDecode\":{\"encoding\":\"GB18030\",\"invalidSequences\":2}}}",
        json);
    ToolApproval decoded = codec.decode(json);
    assertEquals(approval, decoded);
    assertEquals(review, decoded.editReview());

    var input = codec.encodeNode(approval);
    var original = input.deepCopy();
    assertEquals(approval, codec.decodeNode(input));
    assertEquals(original, input, "decoding must not remove editReview from the caller's tree");
  }

  /** 严格 parser 设置独立于 approval 语义拒绝畸形文档。 */
  @Test
  void rejectsMalformedDocumentBoundaries() {
    String json = codec.encode(ToolApproval.notRequired());
    String duplicate = json.replace("\"required\":false", "\"required\":false,\"required\":true");

    assertThrows(NullPointerException.class, () -> codec.encode(null));
    assertThrows(NullPointerException.class, () -> codec.decode(null));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("[]"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(json + " null"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(duplicate));
  }

  /** 精确字段、enum/Instant 语法以及完整的 approval 矩阵都被重新校验。 */
  @Test
  void rejectsCorruptApprovalFacts() {
    assertInvalid(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null,\"decidedAt\":null,\"extra\":1}");
    assertInvalid(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null}");
    assertInvalid(
        "{\"required\":\"false\",\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null,\"decidedAt\":null}");
    assertInvalid(
        "{\"required\":true,\"decision\":\"OTHER\",\"decisionId\":\"d\",\"actorId\":\"not-a-uuid\","
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01Z\"}");
    assertInvalid(
        "{\"required\":true,\"decision\":1,\"decisionId\":\"d\",\"actorId\":\"not-a-uuid\","
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01Z\"}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"not-an-instant\",\"decidedAt\":null}");
    // decisionId 只接受 canonical UUID 文本：大写变体虽可解析，仍必须拒绝。
    assertInvalid(
        "{\"required\":true,\"decision\":\"ALLOWED\","
            + "\"decisionId\":\"00000000-0000-0000-0000-00000000000A\",\"actorId\":\"3\","
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01Z\"}");
    // actorId 只接受规范的正十进制字符串。
    assertInvalid(
        "{\"required\":true,\"decision\":\"ALLOWED\","
            + "\"decisionId\":\"00000000-0000-0000-0000-000000000001\",\"actorId\":\"010\","
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01Z\"}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":1,\"decidedAt\":null}");
    assertInvalid(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\",\"decidedAt\":null}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":\"d\",\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\",\"decidedAt\":null}");
    assertInvalid(
        "{\"required\":true,\"decision\":\"DENIED\",\"decisionId\":\"d\",\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\","
            + "\"decidedAt\":\"2026-08-04T00:00:01Z\"}");
    assertInvalid(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null,\"decidedAt\":null,\"editReview\":null}");
    assertInvalid(
        "{\"required\":false,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":null,\"decidedAt\":null,"
            + "\"editReview\":{\"path\":\"/a\",\"diff\":\"d\","
            + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\",\"decidedAt\":null,"
            + "\"editReview\":{\"path\":\"/a\",\"diff\":\"d\",\"sha256\":\"invalid-sha\"}}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\",\"decidedAt\":null,"
            + "\"editReview\":{\"path\":\"/a\",\"diff\":\"d\"}}");
    assertInvalid(
        "{\"required\":true,\"decision\":null,\"decisionId\":null,\"actorId\":null,"
            + "\"reason\":null,\"requestedAt\":\"2026-08-04T00:00:00Z\",\"decidedAt\":null,"
            + "\"editReview\":[]}");
  }

  private void assertInvalid(String json) {
    assertThrows(IllegalArgumentException.class, () -> codec.decode(json));
  }
}
