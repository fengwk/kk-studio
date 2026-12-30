package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

/** Checks answer shape, question membership, and size before a response is journaled. */
class LocalInteractionServiceTest {
  private static final JsonNode QUESTION =
      json("""
      {"questions":[{"id":"name"},{"id":"choice"}]}
      """);

  @Test
  void rejectsCollapsedAnswersForDuplicateQuestionIds() {
    var duplicate =
        json("""
        {"questions":[{"id":"a"},{"id":"a","secret":true}]}
        """);
    var collapsed =
        json("""
        {"kind":"answered","answers":{"a":{"selected":["Yes"]}}}
        """);
    var error =
        assertThrows(
            DomainException.class,
            () -> LocalInteractionService.validateAndCanonicalize(duplicate, collapsed));
    assertEquals("Duplicate question id", error.getMessage());

    var declined = json("{\"kind\":\"declined\"}");
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalInteractionService.validateAndCanonicalize(duplicate, declined));
    var withValues =
        json("""
        {"kind":"declined","answers":{"a":{"selected":["Yes"]}}}
        """);
    var invalidDecline =
        assertThrows(
            DomainException.class,
            () -> LocalInteractionService.validateAndCanonicalize(duplicate, withValues));
    assertEquals("declined answer must not include values", invalidDecline.getMessage());
  }

  @Test
  void preservesMatchingSelectionsForDistinctQuestionIds() {
    var answer =
        json(
            """
        {"kind":"answered","answers":{"name":{"selected":["Yes"]},"choice":{"selected":["Yes"]}}}
        """);
    assertEquals(answer, json(LocalInteractionService.validateAndCanonicalize(QUESTION, answer)));
  }

  @Test
  void canonicalizesKnownAnswerAndAllowsDecline() {
    assertEquals(
        "{\"answers\":{\"name\":{\"text\":\"hello\"}},\"kind\":\"answered\"}",
        LocalInteractionService.validateAndCanonicalize(
            QUESTION, json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"hello\"}}}")));
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalInteractionService.validateAndCanonicalize(QUESTION, json("{\"kind\":\"declined\"}")));
  }

  @Test
  void canonicalizesObjectsRecursivelyAndIncludesQuestionIdentityInDigest() {
    String first =
        LocalInteractionService.validateAndCanonicalize(
            QUESTION,
            json(
                "{\"kind\":\"answered\",\"answers\":{\"choice\":{\"selected\":[\"a\",\"b\"]},\"name\":{\"text\":\"hello\"}}}"));
    String reordered =
        LocalInteractionService.validateAndCanonicalize(
            QUESTION,
            json(
                "{\"answers\":{\"name\":{\"text\":\"hello\"},\"choice\":{\"selected\":[\"a\",\"b\"]}},\"kind\":\"answered\"}"));

    assertEquals(
        "{\"answers\":{\"choice\":{\"selected\":[\"a\",\"b\"]},\"name\":{\"text\":\"hello\"}},\"kind\":\"answered\"}",
        first);
    assertEquals(first, reordered);
    assertEquals(
        LocalInteractionService.answerDigest("q-1", first),
        LocalInteractionService.answerDigest("q-1", reordered));
    assertNotEquals(
        LocalInteractionService.answerDigest("q-1", first),
        LocalInteractionService.answerDigest("q-2", first));
  }

  @Test
  void rejectsUnknownQuestionAndInvalidAnswerKind() {
    assertThrows(
        DomainException.class,
        () ->
            LocalInteractionService.validateAndCanonicalize(
                QUESTION,
                json("{\"kind\":\"answered\",\"answers\":{\"unknown\":{\"text\":\"x\"}}}")));
    assertThrows(
        DomainException.class,
        () ->
            LocalInteractionService.validateAndCanonicalize(
                QUESTION, json("{\"kind\":\"other\"}")));
  }

  @Test
  void refusesToPersistSecretAnswers() {
    var secret = json("{\"questions\":[{\"id\":\"name\",\"secret\":true}]}");
    assertThrows(
        DomainException.class,
        () ->
            LocalInteractionService.validateAndCanonicalize(
                secret, json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"x\"}}}")));
    assertEquals(
        "{\"kind\":\"declined\"}",
        LocalInteractionService.validateAndCanonicalize(secret, json("{\"kind\":\"declined\"}")));
  }

  @Test
  void enforcesSixteenKibibyteLimit() {
    String text = "x".repeat(16 * 1024);
    JsonNode answer =
        json("{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"%s\"}}}".formatted(text));
    assertThrows(
        DomainException.class,
        () -> LocalInteractionService.validateAndCanonicalize(QUESTION, answer));
  }

  private static JsonNode json(String value) {
    return HarnessJson.STRICT_DECIMAL.readTree(value);
  }
}
