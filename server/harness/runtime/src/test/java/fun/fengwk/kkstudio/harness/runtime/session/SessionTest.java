package fun.fengwk.kkstudio.harness.runtime.session;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.session.Session;

import java.time.Instant;

/** Session 字段约束与 rename 迁移测试。 */
class SessionTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void sessionIsValid() {
    Session session =
        new Session(TestIds.id(1L), "hello", NOW);

    assertEquals(TestIds.id(1L), session.id());
    assertEquals("hello", session.name());
    assertEquals(NOW, session.createdAt());
  }

  @Test
  void rejectsNullIdAndCreatedAt() {
    assertThrows(NullPointerException.class, () -> new Session(null, "hello", NOW));
    assertThrows(
        NullPointerException.class,
        () -> new Session(TestIds.id(1L), "hello", null));
  }

  @Test
  void normalizesNameToSingleLineNonBlank() {
    // 名称统一折叠任意 Unicode 空白为单空格并去除首尾空白（与 Names 工具一致）。
    Session session =
        new Session(
            TestIds.id(1L), "  hello\n\t  world  ", NOW);
    assertEquals("hello world", session.name());
  }

  @Test
  void rejectsBlankAndOverlongNames() {
    // 名称必须非空、至多 256 个 Unicode 码点（超过抛异常，绝不截断）。
    assertThrows(
        IllegalArgumentException.class,
        () -> new Session(TestIds.id(1L), "   ", NOW));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Session(
                TestIds.id(1L), "x".repeat(257), NOW));
  }

  @Test
  void renamePreservesIdentityAndReplacesName() {
    Session session =
        new Session(TestIds.id(1L), "old", NOW);
    Session renamed = session.rename("  new name  ");
    assertEquals(session.id(), renamed.id());
    assertEquals(session.createdAt(), renamed.createdAt());
    assertEquals("new name", renamed.name());
    assertEquals("old", session.name());
  }
}
