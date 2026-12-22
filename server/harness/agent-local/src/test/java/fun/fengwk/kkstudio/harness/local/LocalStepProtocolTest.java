package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class LocalStepProtocolTest {
  @Test
  void invocationIdentityIsStableAndExecutionScoped() {
    UUID execution = new UUID(0, 1);
    assertEquals(
        LocalStepProtocol.invocationId(execution, "a:b"),
        LocalStepProtocol.invocationId(execution, "a:b"));
    assertNotEquals(
        LocalStepProtocol.invocationId(execution, "a"),
        LocalStepProtocol.invocationId(execution, "b"));
    assertNotEquals(
        LocalStepProtocol.invocationId(execution, "a"),
        LocalStepProtocol.invocationId(new UUID(0, 2), "a"));
    assertDoesNotThrow(() -> LocalStepProtocol.invocationId(execution, "a".repeat(256)));
    assertDoesNotThrow(() -> LocalStepProtocol.invocationId(execution, "界".repeat(85)));
    for (String callId : new String[] {null, "", " ", "界".repeat(86)}) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProtocol.invocationId(execution, callId));
    }
    assertThrows(
        LocalStepProtocol.ProtocolException.class, () -> LocalStepProtocol.invocationId(null, "a"));
  }

  @Test
  void validatesOnlyTheCommonEnvelopeWithoutCoercion() {
    String json = "{\"streamEpoch\":\"epoch\",\"seq\":2,\"type\":\"text\"}";
    assertEquals(2, LocalStepProtocol.parseEnvelope(json).path("seq").asLong());
    assertDoesNotThrow(
        () -> LocalStepProtocol.parseEnvelope(json.replace("2", "9223372036854775807")));
    for (String invalid :
        new String[] {
          "[]",
          "null",
          "{",
          "{}",
          json.replace("2", "\"2\""),
          json.replace("2", "0"),
          json.replace("2", "-1"),
          json.replace("2", "2.5"),
          json.replace("2", "9223372036854775808"),
          json.replace("\"epoch\"", "null"),
          json.replace("\"epoch\"", "true"),
          json.replace("\"text\"", "\" \"")
        }) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProtocol.parseEnvelope(invalid));
    }
    var error =
        assertThrows(
            LocalStepProtocol.ProtocolException.class,
            () -> LocalStepProtocol.parseEnvelope("private invalid payload"));
    assertFalse(error.getMessage().contains("private"));
  }
}
