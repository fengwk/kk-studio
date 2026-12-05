package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

/** Checks answer shape, question membership, and size before a response is journaled. */
class LocalQuestionServiceTest {
  private static final JsonNode QUESTION =
      json("""
      {"questions":[{"id":"name"},{"id":"choice"}]}
      """);

  @Test
  void canonicalizesKnownAnswerAndAllowsDecline() {
    assertEquals(
        "{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"hello\"}}}",
        LocalQuestionService.validateAndCanonicalize(
            QUESTION, json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"hello\"}}}")));
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalQuestionService.validateAndCanonicalize(QUESTION, json("{\"kind\":\"declined\"}")));
  }

  @Test
  void rejectsUnknownQuestionAndInvalidAnswerKind() {
    assertThrows(
        DomainException.class,
        () ->
            LocalQuestionService.validateAndCanonicalize(
                QUESTION,
                json("{\"kind\":\"answered\",\"answers\":{\"unknown\":{\"text\":\"x\"}}}")));
    assertThrows(
        DomainException.class,
        () -> LocalQuestionService.validateAndCanonicalize(QUESTION, json("{\"kind\":\"other\"}")));
  }

  @Test
  void enforcesSixteenKibibyteLimit() {
    String text = "x".repeat(16 * 1024);
    JsonNode answer =
        json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"%s\"}}}".formatted(text));
    assertThrows(
        DomainException.class,
        () -> LocalQuestionService.validateAndCanonicalize(QUESTION, answer));
  }

  private static JsonNode json(String value) {
    return HarnessJson.STRICT_DECIMAL.readTree(value);
  }
}
