package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class LocalStepProtocolTest {
  @Test
  void requiresUniqueQuestionIdsAfterNullReplacement() {
    String frame =
        """
        {"streamEpoch":"e","seq":1,"type":"question","requestId":"q","question":{"questions":[
          {"id":"%s","question":"First?","options":[{"label":"Yes"}],"allowOther":false,"multiSelect":false,"secret":false},
          {"id":"%s","question":"Second?","options":[{"label":"Yes"}],"allowOther":false,"multiSelect":false,"secret":false}]}}
        """;
    assertInstanceOf(
        LocalStepFrame.Question.class, LocalStepProtocol.decode(frame.formatted("a", "b")));
    for (String duplicate :
        List.of(frame.formatted("a", "a"), frame.formatted("a\\u0000", "a\uFFFD"))) {
      var error =
          assertThrows(
              LocalStepProtocol.ProtocolException.class, () -> LocalStepProtocol.decode(duplicate));
      assertEquals("Duplicate question id", error.getMessage());
    }
  }

  @Test
  void nativeCallIdentityIsPreservedAndValidated() {
    assertEquals("a:b", decodeCallId("\"a:b\""));
    assertEquals("a", decodeCallId("\"a\""));
    assertNotEquals(decodeCallId("\"a\""), decodeCallId("\"b\""));
    assertEquals("a".repeat(256), decodeCallId("\"" + "a".repeat(256) + "\""));
    assertEquals("界".repeat(85), decodeCallId("\"" + "界".repeat(85) + "\""));
    for (String callId : List.of("null", "\"\"", "\" \"", "\"" + "界".repeat(86) + "\"")) {
      assertThrows(LocalStepProtocol.ProtocolException.class, () -> decodeCallId(callId));
    }
  }

  private static String decodeCallId(String literal) {
    return ((LocalStepFrame.Tool)
            LocalStepProtocol.decode(
                "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"tool\",\"step\":1,\"callId\":"
                    + literal
                    + ",\"tool\":\"t\",\"state\":\"started\",\"action\":{\"kind\":\"other\"}}"))
        .callId();
  }

  @Test
  void rejectsOutOfRangeNumbersLikeMalformedFrameJson() {
    LocalStepProtocol.ProtocolException malformed =
        assertThrows(
            LocalStepProtocol.ProtocolException.class, () -> LocalStepProtocol.decode("{"));
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      LocalStepProtocol.ProtocolException error =
          assertThrows(
              LocalStepProtocol.ProtocolException.class,
              () ->
                  LocalStepProtocol.decode(
                      "{\"streamEpoch\":\"e\",\"seq\":" + literal + ",\"type\":\"resumed\"}"));
      assertEquals(malformed.getClass(), error.getClass());
      assertEquals("Invalid frame JSON", error.getMessage());
      assertEquals(malformed.getMessage(), error.getMessage());
    }
  }

  @Test
  void replacesNulInTextAndFreePayloadStringsAndKeys() {
    var text =
        LocalStepProtocol.decode(
            "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"text\",\"step\":1,\"text\":\"a\\u0000b\"}");
    assertEquals("a\uFFFDb", ((LocalStepFrame.Text) text).text());
    var tool =
        LocalStepProtocol.decode(
            "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"tool\",\"step\":1,\"callId\":\"c\",\"tool\":\"t\\u0000x\",\"state\":\"started\",\"action\":{\"kind\":\"other\",\"command\":\"cmd\\u0000\",\"paths\":[\"p\\u0000q\"]},\"input\":\"{\\\"id\\u0000key\\\":\\\"a\\u0000b\\\"}\",\"output\":{\"text\":\"o\\u0000\",\"images\":0,\"truncated\":false,\"bytes\":1}}");
    assertEquals("t\uFFFDx", ((LocalStepFrame.Tool) tool).tool());
    assertEquals("cmd\uFFFD", ((LocalStepFrame.Tool) tool).action().command());
    assertEquals(List.of("p\uFFFDq"), ((LocalStepFrame.Tool) tool).action().paths());
    assertEquals("{\"id\uFFFDkey\":\"a\uFFFDb\"}", ((LocalStepFrame.Tool) tool).input());
    assertEquals("o\uFFFD", ((LocalStepFrame.Tool) tool).output().text());
    var question =
        LocalStepProtocol.decode(
            "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"question\",\"requestId\":\"q\",\"question\":{\"questions\":[{\"id\":\"i\\u0000\",\"question\":\"Q\\u0000?\",\"header\":\"H\\u0000\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false,\"options\":[{\"label\":\"L\\u0000\",\"description\":\"D\\u0000\"}]}]}}");
    assertEquals(
        "{\"questions\":[{\"id\":\"i\uFFFD\",\"question\":\"Q\uFFFD?\",\"header\":\"H\uFFFD\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false,\"options\":[{\"label\":\"L\uFFFD\",\"description\":\"D\uFFFD\"}]}]}",
        ((LocalStepFrame.Question) question).questionJson());
  }

  @Test
  void rejectsNulOnlyInProtocolIdentifierFields() {
    for (String invalid :
        new String[] {
          "{\"streamEpoch\":\"e\\u0000\",\"seq\":1,\"type\":\"resumed\"}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"input\",\"requestId\":\"r\\u0000\"}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"tool\",\"step\":1,\"callId\":\"c\\u0000\",\"state\":\"started\",\"tool\":\"t\",\"action\":{\"kind\":\"other\"}}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"job\",\"job\":{\"jobId\":\"j\\u0000\",\"kind\":\"SHELL\",\"status\":\"RUNNING\",\"title\":\"t\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"job\",\"job\":{\"jobId\":\"j\",\"callId\":\"c\\u0000\",\"kind\":\"SHELL\",\"status\":\"RUNNING\",\"title\":\"t\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"session\",\"nativeSessionId\":\"n\\u0000\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":true}}",
          "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"question\",\"requestId\":\"q\\u0000\",\"question\":{\"questions\":[{\"id\":\"i\",\"question\":\"Q\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false}]}}"
        }) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProtocol.decode(invalid),
          invalid);
    }
    var freeData =
        LocalStepProtocol.decode(
            "{\"streamEpoch\":\"e\",\"seq\":1,\"type\":\"question\",\"requestId\":\"q\",\"question\":{\"questions\":[{\"id\":\"i\\u0000\",\"question\":\"Q\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false}]}}");
    assertTrue(((LocalStepFrame.Question) freeData).questionJson().contains("i\uFFFD"));
  }

  @Test
  void validatesWireLengthBeforeReplacingNul() {
    String nul = "\\" + "u0000";
    var output =
        assertDoesNotThrow(
            () ->
                LocalStepProtocol.decode(
                    "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"tool\",\"step\":1,\"callId\":\"c\",\"state\":\"ended\",\"tool\":\"Bash\",\"action\":{\"kind\":\"run_command\"},\"result\":\"ok\",\"output\":{\"text\":\""
                        + "a".repeat(16383)
                        + nul
                        + "\",\"images\":0,\"truncated\":true,\"bytes\":20000}}"));
    assertEquals("a".repeat(16383) + "\uFFFD", ((LocalStepFrame.Tool) output).output().text());
    var report =
        (LocalStepFrame.Job)
            assertDoesNotThrow(
                () ->
                    LocalStepProtocol.decode(
                        "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"job\",\"job\":{\"jobId\":\"j\",\"kind\":\"SHELL\",\"status\":\"COMPLETED\",\"title\":\"t\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":false,\"report\":\""
                            + "a".repeat(16383)
                            + nul
                            + "\"}}"));
    assertEquals("a".repeat(16383) + "\uFFFD", report.job().report());
    var text =
        (LocalStepFrame.Text)
            assertDoesNotThrow(
                () ->
                    LocalStepProtocol.decode(
                        "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"text\",\"step\":1,\"text\":\""
                            + "a".repeat(16383)
                            + nul
                            + "\"}"));
    assertEquals("a".repeat(16383) + "\uFFFD", text.text());
    var input =
        (LocalStepFrame.Tool)
            assertDoesNotThrow(
                () ->
                    LocalStepProtocol.decode(
                        "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"tool\",\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"Bash\",\"action\":{\"kind\":\"run_command\"},\"input\":\""
                            + "a".repeat(32767)
                            + nul
                            + "\"}"));
    assertEquals("a".repeat(32767) + "\uFFFD", input.input());
    var question =
        (LocalStepFrame.Question)
            assertDoesNotThrow(
                () ->
                    LocalStepProtocol.decode(
                        "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"question\",\"requestId\":\"q\",\"question\":{\"questions\":[{\"id\":\"i\",\"question\":\"near limit "
                            + "a".repeat(16383)
                            + nul
                            + "\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false}]}}"));
    assertTrue(question.questionJson().contains("\uFFFD"));
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () ->
            LocalStepProtocol.decode(
                "{\"streamEpoch\":\"e\",\"seq\":2,\"type\":\"text\",\"step\":1,\"text\":\""
                    + "a".repeat(16384)
                    + nul
                    + "\"}"));
  }

  @Test
  void validatesOnlyTheCommonEnvelopeWithoutCoercion() {
    String json = "{\"streamEpoch\":\"epoch\",\"seq\":2,\"type\":\"resumed\"}";
    assertEquals(2, LocalStepProtocol.decode(json).seq());
    assertDoesNotThrow(() -> LocalStepProtocol.decode(json.replace("2", "9223372036854775807")));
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
          json.replace("2", "1e2147483648"),
          json.replace("2", "9223372036854775808"),
          json.replace("\"epoch\"", "null"),
          json.replace("\"epoch\"", "true"),
          json.replace("\"resumed\"", "\" \"")
        }) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class, () -> LocalStepProtocol.decode(invalid));
    }
    var error =
        assertThrows(
            LocalStepProtocol.ProtocolException.class,
            () -> LocalStepProtocol.decode("private invalid payload"));
    assertFalse(error.getMessage().contains("private"));
  }
}
