package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        "{\"answers\":{\"name\":{\"text\":\"hello\"}},\"kind\":\"answered\"}",
        LocalQuestionService.validateAndCanonicalize(
            QUESTION, json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"hello\"}}}")));
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalQuestionService.validateAndCanonicalize(QUESTION, json("{\"kind\":\"declined\"}")));
  }

  @Test
  void canonicalizesObjectsRecursivelyAndIncludesQuestionIdentityInDigest() {
    String first =
        LocalQuestionService.validateAndCanonicalize(
            QUESTION,
            json(
                "{\"kind\":\"answered\",\"answers\":{\"choice\":{\"selected\":[\"a\",\"b\"]},\"name\":{\"text\":\"hello\"}}}"));
    String reordered =
        LocalQuestionService.validateAndCanonicalize(
            QUESTION,
            json(
                "{\"answers\":{\"name\":{\"text\":\"hello\"},\"choice\":{\"selected\":[\"a\",\"b\"]}},\"kind\":\"answered\"}"));

    assertEquals(
        "{\"answers\":{\"choice\":{\"selected\":[\"a\",\"b\"]},\"name\":{\"text\":\"hello\"}},\"kind\":\"answered\"}",
        first);
    assertEquals(first, reordered);
    assertEquals(
        LocalQuestionService.answerDigest("q-1", first),
        LocalQuestionService.answerDigest("q-1", reordered));
    assertNotEquals(
        LocalQuestionService.answerDigest("q-1", first),
        LocalQuestionService.answerDigest("q-2", first));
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
  void refusesToPersistSecretAnswers() {
    var secret = json("{\"questions\":[{\"id\":\"name\",\"secret\":true}]}");
    assertThrows(
        DomainException.class,
        () ->
            LocalQuestionService.validateAndCanonicalize(
                secret, json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"x\"}}}")));
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalQuestionService.validateAndCanonicalize(secret, json("{\"kind\":\"declined\"}")));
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
