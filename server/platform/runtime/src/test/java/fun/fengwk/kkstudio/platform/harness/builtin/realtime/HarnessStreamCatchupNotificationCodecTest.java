package fun.fengwk.kkstudio.platform.harness.builtin.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.UUID;

/** 锁定跨节点追帧 envelope 的 canonical 编码与严格解码边界。 */
class HarnessStreamCatchupNotificationCodecTest {

  private static final UUID ORIGIN = new UUID(0L, 900L);
  private static final Long THREAD = 1L;
  private static final Long INVOCATION = 2L;

  private final HarnessStreamCatchupNotificationCodec codec =
      new HarnessStreamCatchupNotificationCodec();

  @Test
  void shouldRoundTripCanonicalEnvelope() {
    HarnessStreamCatchupNotificationCodec.Envelope envelope =
        new HarnessStreamCatchupNotificationCodec.Envelope(ORIGIN, THREAD, INVOCATION, 3);

    String payload = codec.encode(envelope);

    assertEquals(
        "{\"originNodeId\":\"00000000-0000-0000-0000-000000000384\","
            + "\"threadId\":\"1\","
            + "\"invocationId\":\"2\",\"attempt\":3}",
        payload);
    assertEquals(envelope, codec.decode(payload));
  }

  @Test
  void shouldRejectUnknownMissingDuplicateAndTrailingFields() {
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":3,\"extra\":1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace(",\"attempt\":3", "")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":3,\"attempt\":3")));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(validJson() + " trailing"));
    assertThrows(
        IllegalArgumentException.class, () -> codec.decode(validJson() + "{\"attempt\":3}"));
  }

  @Test
  void shouldRejectOutOfIntRangeNullAndWrongTypedFields() {
    // 超过 int 的 JSON 整数在 tree 中成为 long/biginteger 节点，必须与 null/错类型一样被拒绝。
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":2147483648")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":9223372036854775808")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":null")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":true")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":[3]")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                validJson()
                    .replace(
                        "\"originNodeId\":\"00000000-0000-0000-0000-000000000384\"",
                        "\"originNodeId\":null")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"threadId\":\"1\"", "\"threadId\":1")));
  }

  @Test
  void shouldRejectNonCanonicalIdAndNonPositiveOrNonIntegerAttempt() {
    assertThrows(
        IllegalArgumentException.class, () -> codec.decode(validJson().replace("2", "02")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":0")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":-1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":\"3\"")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(validJson().replace("\"attempt\":3", "\"attempt\":3.5")));
  }

  private static String validJson() {
    return "{\"originNodeId\":\"00000000-0000-0000-0000-000000000384\","
        + "\"threadId\":\"1\","
        + "\"invocationId\":\"2\",\"attempt\":3}";
  }

  @Test
  void rejectsNonCanonicalOriginWithoutEchoingInput() {
    String invalid = "1-2-3-4-5";
    String payload = validJson().replace(ORIGIN.toString(), invalid);
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> codec.decode(payload));
    assertTrue(error.getMessage().contains("originNodeId"));
    assertTrue(error.getMessage().contains("UUID"));
    assertFalse(error.getMessage().contains("十进制"));
    assertFalse(error.getMessage().contains(invalid));
    assertNull(error.getCause());
  }
}
