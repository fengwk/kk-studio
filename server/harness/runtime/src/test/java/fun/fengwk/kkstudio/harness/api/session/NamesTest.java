package fun.fengwk.kkstudio.harness.api.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Names 名称规范化 / 派生工具的白盒单元测试。 */
class NamesTest {

  @Test
  void normalizeCollapsesUnicodeWhitespaceToSingleSpaceAndTrims() {
    // 任意 Unicode 空白（含 \t \n 换行）折叠为单个普通空格；首尾（含全角空白 / NBSP 等 Unicode 空白）也一并去除。
    assertEquals("a b c", Names.normalize("  a\t b\n c  "));
    assertEquals("a b", Names.normalize("a\u3000\u3000b"));
    assertEquals("a b", Names.normalize(" \u3000a\u00a0\u00a0b\u2003 "));
    assertEquals("a", Names.normalize("\u00a0\u3000a\u2007"));
  }

  @Test
  void normalizeAcceptsUpToMaxCodePointsButRejectsOverlongNames() {
    // 手工名称上限 256 个 Unicode 码点：恰好 256 接受；超过 256 直接抛 IllegalArgumentException（绝不截断）。
    String exactly256 = "x".repeat(256);
    assertEquals(exactly256, Names.normalize(exactly256));
    assertThrows(IllegalArgumentException.class, () -> Names.normalize("x".repeat(257)));

    // emoji 按码点计数：256 个 emoji（256 码点 / 512 码元）接受，257 个拒绝。
    String emoji256 = "\uD83D\uDE00".repeat(256);
    assertEquals(emoji256, Names.normalize(emoji256));
    assertThrows(IllegalArgumentException.class, () -> Names.normalize("\uD83D\uDE00".repeat(257)));
  }

  @Test
  void normalizeRejectsNullAndBlank() {
    assertThrows(NullPointerException.class, () -> Names.normalize(null));
    assertThrows(IllegalArgumentException.class, () -> Names.normalize(""));
    assertThrows(IllegalArgumentException.class, () -> Names.normalize("   \t\n  "));
    // 纯 Unicode 空白同样视为 blank。
    assertThrows(IllegalArgumentException.class, () -> Names.normalize("\u3000\u00a0"));
  }

  @Test
  void rootThreadNameIsStable() {
    // NEW_SESSION 创建的 ROOT Thread 固定名 main；分支 Thread 名称由调用方显式给出。
    assertEquals("main", Names.rootThreadName());
  }
}
