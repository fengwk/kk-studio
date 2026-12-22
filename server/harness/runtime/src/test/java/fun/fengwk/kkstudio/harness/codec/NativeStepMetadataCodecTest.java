package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.math.BigDecimal;

class NativeStepMetadataCodecTest {
  @Test
  void roundTripsUnknownUsageAndExactDecimalCost() {
    var step =
        new NativeStepMetadata(
            "claude", "model", "high", 12L, 100L, new BigDecimal("0.123456789"), "USD", true, true);
    var metadata =
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, null, null, null, null, null, null, step);
    var json = HistoryValueCodecs.encodeAssistantMetadata(metadata);
    assertTrue(json.get("usage").isNull());
    assertTrue(json.get("nativeStep").get("costAmount").isString());
    assertEquals(metadata, HistoryValueCodecs.decodeAssistantMetadata(json));
    json.withObject("nativeStep").put("unknown", true);
    assertThrows(
        IllegalArgumentException.class, () -> HistoryValueCodecs.decodeAssistantMetadata(json));
  }

  @Test
  void rejectsCloudUnknownUsageAndInvalidNativeFacts() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new AssistantMessageMetadata(GenerationStopReason.COMPLETE, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new NativeStepMetadata("", null, null, null, null, null, null, false, false));
    assertThrows(
        IllegalArgumentException.class,
        () -> new NativeStepMetadata("pi", null, null, -1L, null, null, null, false, false));
    assertThrows(
        IllegalArgumentException.class,
        () -> new NativeStepMetadata("pi", null, null, null, -1L, null, null, false, false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeStepMetadata(
                "pi", null, null, null, null, new BigDecimal("-1"), "USD", false, false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeStepMetadata(
                "pi", null, null, null, null, BigDecimal.ONE, null, false, false));
    assertThrows(
        IllegalArgumentException.class,
        () -> new NativeStepMetadata("pi", null, null, null, null, null, "USD", false, false));
  }
}
