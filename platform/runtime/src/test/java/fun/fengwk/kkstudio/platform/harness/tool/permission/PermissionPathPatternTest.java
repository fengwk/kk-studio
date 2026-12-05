package fun.fengwk.kkstudio.platform.harness.tool.permission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 公共 {@link PermissionPathPattern} 的事实测试：compile+validate 语义（negation/comment/空/无效 fail-fast，转义
 * literal 放行）与 path 匹配语义（basename、{@code *}/{@code **}、根锚定、directory rule）和持久化安全子集校验完全相同。
 */
class PermissionPathPatternTest {

  /** 与持久化边界一致：negation、comment、空白与无效形态都必须被拒绝。 */
  @Test
  void rejectsNegationCommentBlankAndInvalidPatterns() {
    for (String invalid :
        List.of("!logs/", "#comment", " ", "", "[unclosed-class", "\\", "logs/\\")) {
      assertThrows(
          IllegalArgumentException.class, () -> PermissionPathPattern.of(invalid), invalid);
      assertThrows(
          IllegalArgumentException.class, () -> PermissionPathPattern.validate(invalid), invalid);
    }
    assertThrows(NullPointerException.class, () -> PermissionPathPattern.of(null));
    assertThrows(NullPointerException.class, () -> PermissionPathPattern.validate(null));
  }

  /** 转义后的 literal（{@code \!}/{@code \#}）不是 negation/comment，放行且可正常匹配。 */
  @Test
  void supportsEscapedLiteralPatterns() {
    assertTrue(PermissionPathPattern.of("\\!literal.txt").matches("!literal.txt", false));
    assertTrue(PermissionPathPattern.of("\\#literal.txt").matches("#literal.txt", false));
    assertFalse(PermissionPathPattern.of("\\#literal.txt").matches("other.txt", false));
  }

  /**
   * Basename patterns match at any depth; {@code *} stays within a segment and {@code **} crosses
   * segments.
   */
  @Test
  void matchesSegmentAwarePathPatterns() {
    PermissionPathPattern buildLogs = PermissionPathPattern.of("build.log");
    assertTrue(buildLogs.matches("build.log", false));
    assertTrue(buildLogs.matches("a/build.log", false));
    assertTrue(buildLogs.matches("a/b/c/build.log", false));
    assertFalse(buildLogs.matches("build.txt", false));

    // basename `*.tmp` 匹配任意层级的同名 basename（与 evaluator 长期契约一致）。
    PermissionPathPattern basenameStar = PermissionPathPattern.of("*.tmp");
    assertTrue(basenameStar.matches("x.tmp", false));
    assertTrue(basenameStar.matches("a/x.tmp", false), "basename star matches at any depth");

    // 带斜杠 pattern 的 `*` 不跨 `/`；无前导斜杠不入其它目录。
    PermissionPathPattern docsStar = PermissionPathPattern.of("docs/*.md");
    assertTrue(docsStar.matches("docs/a.md", false));
    assertFalse(docsStar.matches("docs/deep/a.md", false), "star must not cross '/'");
    assertFalse(docsStar.matches("a/docs/a.md", false));

    PermissionPathPattern doubleStar = PermissionPathPattern.of("**/node_modules/**");
    assertTrue(doubleStar.matches("node_modules/a.js", false));
    assertTrue(doubleStar.matches("a/b/node_modules/c.js", false));
    assertFalse(doubleStar.matches("a.js", false));
    assertFalse(doubleStar.matches("node_modules", true));

    PermissionPathPattern intermediateDoubleStar = PermissionPathPattern.of("docs/**/README.md");
    assertTrue(intermediateDoubleStar.matches("docs/README.md", false));
    assertTrue(intermediateDoubleStar.matches("docs/a/b/README.md", false));
    assertFalse(intermediateDoubleStar.matches("other/docs/README.md", false));

    PermissionPathPattern embeddedDoubleStar = PermissionPathPattern.of("docs/**name.md");
    assertTrue(embeddedDoubleStar.matches("docs/filename.md", false));
    assertFalse(embeddedDoubleStar.matches("docs/deep/filename.md", false));
  }

  /** Question marks and character classes match characters within one path segment. */
  @Test
  void matchesQuestionMarkAndCharacterClassesWithinBasenames() {
    PermissionPathPattern pattern = PermissionPathPattern.of("file?.[ch]");
    assertTrue(pattern.matches("file1.c", false));
    assertTrue(pattern.matches("nested/file2.h", false));
    assertFalse(pattern.matches("file12.c", false));
    assertFalse(pattern.matches("file1.java", false));
    assertFalse(PermissionPathPattern.of("file[!0].txt").matches("file0.txt", false));
    assertTrue(PermissionPathPattern.of("file[a-c].txt").matches("fileb.txt", false));
    assertTrue(PermissionPathPattern.of("[[:digit:]].txt").matches("5.txt", false));
    assertFalse(PermissionPathPattern.of("[\\d].txt").matches("5.txt", false));
  }

  /** Root-anchored patterns match only from the root; directory-only patterns cover descendants. */
  @Test
  void keepsLeadingSlashAnchoringAndDirectoryRuleCoverage() {
    PermissionPathPattern anchored = PermissionPathPattern.of("/top.log");
    assertTrue(anchored.matches("top.log", false));
    assertFalse(anchored.matches("a/top.log", false));

    PermissionPathPattern docs = PermissionPathPattern.of("docs/");
    assertTrue(docs.matches("docs", true));
    assertTrue(docs.matches("docs/a.txt", false), "directory rule must cover descendants");
    assertTrue(docs.matches("a/docs/b.txt", false), "directory-only rule matches at any depth");
    assertFalse(docs.matches("docs.txt", false));
    assertFalse(docs.matches("docs", false), "directory-only rule does not match a same-name file");
  }

  /** A rule matching a directory by name or root-relative prefix also covers its contents. */
  @Test
  void includesMatchingParentDirectoriesWithoutTrailingSlash() {
    assertTrue(PermissionPathPattern.of("private").matches("a/private/file.txt", false));
    assertTrue(PermissionPathPattern.of("/private").matches("private/file.txt", false));
    assertFalse(PermissionPathPattern.of("/private").matches("a/private/file.txt", false));
    assertTrue(PermissionPathPattern.of("/top/private").matches("top/private/file.txt", false));
    assertFalse(PermissionPathPattern.of("/top/private").matches("top/private-2/file.txt", false));
  }
}
