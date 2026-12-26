package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;

import java.util.List;

/** 意图：客户端入参的错误码/文案保持原样。 */
class IdeInputsTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");

  @Test
  void directoryAllowsAbsenceButRejectsBlankOversizeAndControlCharacters() {
    assertNull(IdeOpenIntent.requireDirectory(null));
    assertEquals("/workspace", IdeOpenIntent.requireDirectory("/workspace"));
    assertValidation(
        "directory must not be blank when present", () -> IdeOpenIntent.requireDirectory(" "));
    assertValidation(
        "directory exceeds 4096 characters",
        () -> IdeOpenIntent.requireDirectory("/" + "a".repeat(4096)));
    assertValidation(
        "directory must not contain control characters",
        () -> IdeOpenIntent.requireDirectory("/a\tb"));
  }

  /** 与 Daemon 侧同一控制字符集合（C0、DEL 与 C1）和同一码点计长，保证 Studio 放行的值 Daemon 不会拒绝。 */
  @Test
  void directoryRejectsC1AndCountsCodePointsLikeDaemonProtocol() {
    for (String c1 : List.of("/a\u0080", "/a\u0085b", "/a\u009f")) {
      assertValidation(
          "directory must not contain control characters",
          () -> IdeOpenIntent.requireDirectory(c1));
    }
    String supplementary = "\ud83d\ude00".repeat(4096);
    assertEquals(supplementary, IdeOpenIntent.requireDirectory(supplementary));
    assertValidation(
        "directory exceeds 4096 characters",
        () -> IdeOpenIntent.requireDirectory(supplementary + "\ud83d\ude00"));
  }

  @Test
  void directoryRejectsUnpairedSurrogates() {
    for (String invalid : List.of("/a\ud800", "/a\udc00", "\ud800a", "\ud83d\ude00\ud800")) {
      assertValidation(
          "directory must be valid Unicode", () -> IdeOpenIntent.requireDirectory(invalid));
    }
  }

  @Test
  void epochAndViewIdKeepTheirValidationErrors() {
    assertEquals(7L, IdeInputs.requireEpoch(7L));
    assertValidation("bindingEpoch must be positive", () -> IdeInputs.requireEpoch(null));
    assertValidation("bindingEpoch must be positive", () -> IdeInputs.requireEpoch(0L));

    assertEquals(
        "viewId must be a canonical UUID",
        assertThrows(DomainException.class, () -> IdeInputs.requireViewId("bad")).getMessage());
    assertEquals(
        "viewId must be a canonical UUID",
        assertThrows(DomainException.class, () -> IdeInputs.requireViewId(null)).getMessage());
  }

  @Test
  void requiredCurrentInstanceReportsMissingFormAndReplacement() {
    assertEquals(
        IDENTITY.daemonInstanceId(),
        IdeInputs.requireCurrentInstance(
            IDENTITY.daemonInstanceId(), "expected is required", IDENTITY));

    assertValidation(
        "expected is required",
        () -> IdeInputs.requireCurrentInstance(null, "expected is required", IDENTITY));
    assertValidation(
        "expectedDaemonInstanceId must be a canonical UUID",
        () -> IdeInputs.requireCurrentInstance("nope", "expected is required", IDENTITY));

    DomainException replaced =
        assertThrows(
            DomainException.class,
            () ->
                IdeInputs.requireCurrentInstance(
                    "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "expected is required", IDENTITY));
    assertEquals("VIEW_GONE", replaced.reason());
    assertEquals("environment daemon instance has been replaced", replaced.getMessage());
  }

  @Test
  void protocolPathIsRequiredInDaemonReplies() {
    assertEquals("/ws", IdeInputs.requireProtocolPath("/ws", "workspacePath"));
    assertEquals(
        "daemon did not return workspacePath",
        assertThrows(
                DomainException.class, () -> IdeInputs.requireProtocolPath(" ", "workspacePath"))
            .getMessage());
  }

  private static void assertValidation(String message, Executable call) {
    DomainException error = assertThrows(DomainException.class, call);
    assertEquals("environment", error.resource());
    assertEquals(message, error.getMessage());
  }
}
