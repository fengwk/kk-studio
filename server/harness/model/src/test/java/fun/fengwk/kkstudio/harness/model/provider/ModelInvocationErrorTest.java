package fun.fengwk.kkstudio.harness.model.provider;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;

/** {@link ModelInvocationError} 的重试候选判定与 httpStatus 边界。 */
class ModelInvocationErrorTest {

  @Test
  void threeVetoesAreNeverRetryCandidates() {
    assertFalse(
        new ModelInvocationError(
                ProviderErrorKind.TRANSIENT,
                "server error",
                503,
                new ModelFailureMetadata(null, null, false, null))
            .retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "too long", 503)
            .retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "too long").retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.CANCELLED, "cancelled").retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.CANCELLED, "cancelled", 499).retryCandidate());
  }

  @Test
  void httpCandidatesKeepOnlyThreeVetoes() {
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.AUTHENTICATION, "forbidden", 403)
            .retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.AUTHENTICATION, "auth", 503).retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.BILLING, "payment", 402).retryCandidate());
    assertTrue(new ModelInvocationError(ProviderErrorKind.BILLING, "quota", 429).retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.REQUEST_BODY_LIMIT, "large", 413)
            .retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, "bad", 400).retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.INVALID_RESPONSE, "redirect", 301)
            .retryCandidate());
  }

  @Test
  void nonHttpOnlyTransientAndInvalidResponseAreCandidates() {
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.AUTHENTICATION, "auth").retryCandidate());
    assertFalse(new ModelInvocationError(ProviderErrorKind.BILLING, "quota").retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, "bad").retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.REQUEST_BODY_LIMIT, "body too large")
            .retryCandidate());
    assertFalse(new ModelInvocationError(ProviderErrorKind.MEDIA_LIMIT, "media").retryCandidate());
    assertFalse(
        new ModelInvocationError(ProviderErrorKind.OUTBOUND_PROXY_CONFLICT, "proxy")
            .retryCandidate());
    assertTrue(new ModelInvocationError(ProviderErrorKind.TRANSIENT, "down").retryCandidate());
    assertTrue(
        new ModelInvocationError(ProviderErrorKind.INVALID_RESPONSE, "broken").retryCandidate());
  }

  @Test
  void httpStatusBoundaryRejectsOutsideStructuredRange() {
    assertTrue(new ModelInvocationError(ProviderErrorKind.TRANSIENT, "m", 100).httpStatus() == 100);
    assertTrue(new ModelInvocationError(ProviderErrorKind.TRANSIENT, "m", 599).httpStatus() == 599);
    assertThrows(
        IllegalArgumentException.class,
        () -> new ModelInvocationError(ProviderErrorKind.TRANSIENT, "m", 99));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ModelInvocationError(ProviderErrorKind.TRANSIENT, "m", 600));
  }
}
