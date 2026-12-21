package fun.fengwk.kkstudio.harness.model.provider.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;

/** Assistant 历史 warning 的编码契约。 */
class ProviderToolCallDiagnosticJsonCodecTest {

  private final ProviderToolCallDiagnosticJsonCodec codec =
      new ProviderToolCallDiagnosticJsonCodec();

  @Test
  void encodesDiagnosticFieldsWithoutReinterpretingPartialJson() {
    String partial = "{\"cmd\": \"echo unclosed string";
    var diagnostic =
        new ProviderToolCallDiagnostic(
            1, "call-bad-1", "shell_exec", partial, "JSON arguments parse failed");
    var encoded = JsonValues.readTree(codec.encode(diagnostic));
    assertEquals(6, encoded.size());
    assertEquals("tool_call_diagnostic", encoded.path("type").asString());
    assertEquals(1, encoded.path("callIndex").asInt());
    assertEquals(diagnostic.id(), encoded.path("id").asString());
    assertEquals(diagnostic.name(), encoded.path("name").asString());
    assertEquals(partial, encoded.path("partialArguments").asString());
    assertEquals(diagnostic.message(), encoded.path("message").asString());
  }

  @Test
  void encodesNullableIdentityFieldsInCanonicalOrder() {
    var diagnostic = new ProviderToolCallDiagnostic(0, null, null, "partial", "error message");
    assertEquals(
        "{\"type\":\"tool_call_diagnostic\",\"callIndex\":0,\"id\":null,\"name\":null,"
            + "\"partialArguments\":\"partial\",\"message\":\"error message\"}",
        codec.encode(diagnostic));
  }

  @Test
  void normalizesNullPartialArgumentsAsEmptyObservedPrefix() {
    var diagnostic =
        new ProviderToolCallDiagnostic(
            1, "call-null-args", "fetch", null, "tool call truncated before arguments received");
    var encoded = JsonValues.readTree(codec.encode(diagnostic));
    assertEquals(diagnostic.callIndex(), encoded.path("callIndex").asInt());
    assertEquals(diagnostic.id(), encoded.path("id").asString());
    assertEquals(diagnostic.name(), encoded.path("name").asString());
    assertEquals("", encoded.path("partialArguments").asString());
    assertEquals(diagnostic.message(), encoded.path("message").asString());
  }
}
