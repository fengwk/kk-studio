package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;

import java.util.function.Consumer;

/** {@link ToolEditReviewJsonCodec} 与 {@link ToolEditReview} / {@link ExpectedFile} 的严格编解码和约束测试。 */
class ToolEditReviewJsonCodecTest {

  private static final String VALID_SHA256 =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String VALID_PATH = "/srv/repo/src/App.java";
  private static final String VALID_DIFF = "-1|old line\n+1|new line";
  private static final String VALID_JSON =
      "{\"path\":\""
          + VALID_PATH
          + "\",\"diff\":\"-1|old line\\n+1|new line\",\"sha256\":\""
          + VALID_SHA256
          + "\"}";
  private static final String VALID_LOSSY_JSON =
      "{\"path\":\""
          + VALID_PATH
          + "\",\"diff\":\"-1|old line\\n+1|new line\",\"sha256\":\""
          + VALID_SHA256
          + "\",\"lossyDecode\":{\"encoding\":\"GB18030\",\"invalidSequences\":3}}";

  private final ToolEditReviewJsonCodec codec = new ToolEditReviewJsonCodec();

  @Test
  void roundTripsValidReviewExactJson() {
    ToolEditReview review =
        new ToolEditReview(new ExpectedFile(VALID_PATH, VALID_SHA256), VALID_DIFF, null);

    ObjectNode node = codec.encodeNode(review);
    assertEquals(VALID_PATH, node.get("path").stringValue());
    assertEquals(VALID_DIFF, node.get("diff").stringValue());
    assertEquals(VALID_SHA256, node.get("sha256").stringValue());
    assertFalse(node.has("lossyDecode"));

    ToolEditReview decoded = codec.decode(VALID_JSON);
    assertEquals(review, decoded);
    assertEquals(review, codec.decodeNode(node));
  }

  @Test
  void roundTripsLossyDecodeAndOmitsItWhenAbsent() {
    ToolEditReview review =
        new ToolEditReview(
            new ExpectedFile(VALID_PATH, VALID_SHA256),
            VALID_DIFF,
            new ToolEditReview.LossyDecode("GB18030", 3));

    ObjectNode node = codec.encodeNode(review);
    assertEquals("GB18030", node.get("lossyDecode").get("encoding").stringValue());
    assertEquals(3, node.get("lossyDecode").get("invalidSequences").intValue());
    assertEquals(VALID_LOSSY_JSON, InvocationJsonSupport.write(node, "editReview"));
    assertEquals(review, codec.decode(VALID_LOSSY_JSON));
    assertEquals(review, codec.decodeNode(node));
  }

  @Test
  void roundTripsNewFileReviewWithoutSha() {
    ToolEditReview review =
        new ToolEditReview(new ExpectedFile(VALID_PATH, null), "+1|new line", null);

    assertEquals(
        "{\"path\":\"" + VALID_PATH + "\",\"diff\":\"+1|new line\",\"sha256\":null}",
        InvocationJsonSupport.write(codec.encodeNode(review), "editReview"));
    assertEquals(review, codec.decode(codec.encodeNode(review).toString()));
  }

  @Test
  void expectedFileEnforcesPathAndShaFormat() {
    assertThrows(NullPointerException.class, () -> new ExpectedFile(null, VALID_SHA256));
    assertNull(new ExpectedFile(VALID_PATH, null).sha256());
    assertThrows(IllegalArgumentException.class, () -> new ExpectedFile("", VALID_SHA256));
    assertThrows(IllegalArgumentException.class, () -> new ExpectedFile("   ", VALID_SHA256));

    // Sha256 必须是 64 位小写 hex
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExpectedFile(VALID_PATH, VALID_SHA256.toUpperCase()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExpectedFile(VALID_PATH, VALID_SHA256.substring(1)));
    assertThrows(
        IllegalArgumentException.class, () -> new ExpectedFile(VALID_PATH, VALID_SHA256 + "0"));
    assertThrows(
        IllegalArgumentException.class, () -> new ExpectedFile(VALID_PATH, "g".repeat(64)));
  }

  @Test
  void toolEditReviewEnforcesDiffAndLossyDecodeConstraints() {
    ExpectedFile expectedFile = new ExpectedFile(VALID_PATH, VALID_SHA256);
    assertThrows(NullPointerException.class, () -> new ToolEditReview(null, VALID_DIFF, null));
    assertThrows(NullPointerException.class, () -> new ToolEditReview(expectedFile, null, null));
    assertThrows(IllegalArgumentException.class, () -> new ToolEditReview(expectedFile, "", null));

    assertThrows(NullPointerException.class, () -> new ToolEditReview.LossyDecode(null, 1));
    assertThrows(IllegalArgumentException.class, () -> new ToolEditReview.LossyDecode("   ", 1));
    assertThrows(IllegalArgumentException.class, () -> new ToolEditReview.LossyDecode("UTF-8", 0));
    assertThrows(IllegalArgumentException.class, () -> new ToolEditReview.LossyDecode("UTF-8", -1));
  }

  @Test
  void rejectsMalformedDocumentBoundaries() {
    assertThrows(NullPointerException.class, () -> codec.encodeNode(null));
    assertThrows(NullPointerException.class, () -> codec.decode(null));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(""));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("   "));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("[]"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("\"string\""));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("123"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(VALID_JSON + " trailing"));
  }

  @Test
  void rejectsMissingOrUnknownFields() {
    assertInvalidReview(node -> node.remove("path"));
    assertInvalidReview(node -> node.remove("diff"));
    assertInvalidReview(node -> node.remove("sha256"));
    assertInvalidReview(node -> node.put("extra", 1));
  }

  @Test
  void rejectsInvalidFieldValues() {
    assertInvalidReview(node -> node.putNull("path"));
    assertInvalidReview(node -> node.putNull("diff"));
    assertInvalidReview(node -> node.put("path", 123));
    assertInvalidReview(node -> node.put("diff", true));
    assertInvalidReview(node -> node.putObject("sha256"));
    assertInvalidReview(node -> node.put("diff", ""));
    assertInvalidReview(node -> node.put("sha256", "bad-sha"));
    assertInvalidReview(node -> node.put("path", "   "));
  }

  private void assertInvalidReview(Consumer<ObjectNode> change) {
    ObjectNode node = codec.encodeNode(codec.decode(VALID_JSON));
    change.accept(node);
    assertInvalid(node.toString());
  }

  @Test
  void rejectsMalformedLossyDecode() {
    ToolEditReview review = codec.decode(VALID_LOSSY_JSON);
    assertEquals(
        review, codec.decode(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":3}")));
    assertInvalid(lossyJson("null"));
    assertInvalid(lossyJson("[]"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\"}"));
    assertInvalid(lossyJson("{\"invalidSequences\":3}"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":3,\"extra\":1}"));
    assertInvalid(lossyJson("{\"encoding\":\"   \",\"invalidSequences\":3}"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":0}"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":-1}"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":1.5}"));
    assertInvalid(lossyJson("{\"encoding\":\"GB18030\",\"invalidSequences\":\"3\"}"));
    assertInvalid(lossyJson("{\"encoding\":7,\"invalidSequences\":3}"));
  }

  private String lossyJson(String lossyDecode) {
    ObjectNode node = codec.encodeNode(codec.decode(VALID_LOSSY_JSON));
    node.set("lossyDecode", InvocationJsonSupport.parse(lossyDecode, "lossyDecode"));
    return node.toString();
  }

  private void assertInvalid(String json) {
    assertThrows(IllegalArgumentException.class, () -> codec.decode(json));
  }
}
