package fun.fengwk.kkstudio.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * filesystem-root 坐标契约：Unix 去掉 root 前缀、Windows drive/UNC 保留 root-qualified，折叠 {@code .}/{@code ..}
 * 且不越出 root；坐标交给 path pattern 匹配器时，锚定 pattern 与 basename/directory pattern 的命中范围必须确定。
 */
class LexicalTargetPathTest {

  // pi-base docs/tools/read.zh-CN.md: relative paths resolve against workdir.
  @ParameterizedTest
  @CsvSource({
    "/srv/repo,src/a.txt,/srv/repo/src/a.txt",
    "/srv/repo,../secret,/srv/secret",
    "/srv/repo,a/../../secret,/srv/secret",
    "/srv/repo,../../../../secret,/secret",
    "/srv/repo,/tmp/a/../b,/tmp/b",
    "C:/repo,src\\a.txt,C:/repo/src/a.txt",
    "C:/repo,C://repo/a/../secret,C:/repo/secret",
    "c:\\repo,../secret,C:/secret",
    "C:/repo,..\\..\\..\\secret,C:/secret",
    "//host/share/repo,..\\secret,//host/share/secret",
    "//host/share/repo,../../../secret,//host/share/secret",
    "/srv/repo,resource://files/id,resource://files/id",
    "/srv/repo,jdt://contents/id,jdt://contents/id",
    "/srv/repo,file:///tmp/a.class,file:///tmp/a.class",
    "/srv/repo,a\\b,/srv/repo/a\\b"
  })
  void resolvesAgainstFrozenDirectory(String base, String path, String expected) {
    assertEquals(expected, LexicalTargetPath.resolve(base, path));
    assertEquals(expected, LexicalTargetPath.resolve(base, expected));
  }

  @ParameterizedTest
  @ValueSource(strings = {"C:foo", "C:two\nlines", "C:", "\\foo", ""})
  void rejectsAmbiguousOrEmptyPaths(String path) {
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.resolve("C:/repo", path));
  }

  @ParameterizedTest
  @ValueSource(strings = {"中:/src", "é:\\src", "K:/src", "ｃ:/src"})
  void onlyAsciiLettersIdentifyWindowsDrives(String path) {
    assertFalse(LexicalTargetPath.isAbsolute(path));
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.permissionTarget(path));
    assertEquals("/repo/" + path, LexicalTargetPath.resolve("/repo", path));
  }

  @Test
  void rejectsInvalidBasesAndNul() {
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.resolve("repo", "a"));
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.resolve(null, "a"));
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.resolve("/repo", "a\0b"));
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.resolve("/repo", null));
  }

  @Test
  void detectsSupportedAbsoluteFormsOnly() {
    assertTrue(LexicalTargetPath.isAbsolute("/srv/proj/a.txt"));
    assertTrue(LexicalTargetPath.isAbsolute("/"));
    assertTrue(LexicalTargetPath.isAbsolute("C:/proj/a.txt"));
    assertTrue(LexicalTargetPath.isAbsolute("c:\\proj\\a.txt"));
    assertTrue(LexicalTargetPath.isAbsolute("//server/share/proj/a.txt"));
    assertTrue(LexicalTargetPath.isAbsolute("\\\\server\\share\\proj\\a.txt"));

    assertFalse(LexicalTargetPath.isAbsolute(null));
    assertFalse(LexicalTargetPath.isAbsolute(""));
    assertFalse(LexicalTargetPath.isAbsolute("   "));
    assertFalse(LexicalTargetPath.isAbsolute("src/a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("./a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("C:a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("s3:/bucket/a.txt"));
    assertFalse(
        LexicalTargetPath.isAbsolute("resource://files/00000000-0000-0000-0000-000000000001"));
    assertFalse(LexicalTargetPath.isAbsolute("file:///srv/a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("https://example.com/a.txt"));
  }

  @Test
  void computesFilesystemRootCoordinates() {
    assertEquals("srv/proj/a.txt", LexicalTargetPath.permissionCoordinate("/srv/proj/a.txt"));
    assertEquals(
        "srv/proj/a.txt", LexicalTargetPath.permissionCoordinate("/srv/proj/./b/../a.txt"));
    assertEquals("", LexicalTargetPath.permissionCoordinate("/"));
    // 折叠不越出 root。
    assertEquals("a.txt", LexicalTargetPath.permissionCoordinate("/../a.txt"));
    assertEquals("a.txt", LexicalTargetPath.permissionCoordinate("/../../a.txt"));
    // Windows drive/UNC 保留 root-qualified 前缀，避免丢失盘符/主机。
    assertEquals("C:/proj/a.txt", LexicalTargetPath.permissionCoordinate("C:\\proj\\a.txt"));
    // drive letter 归一为大写，避免 C:/ 与 c:/ 被当作两个 root。
    assertEquals("C:/proj/a.txt", LexicalTargetPath.permissionCoordinate("c:/proj/a.txt"));
    assertEquals(
        "//server/share/proj/a.txt",
        LexicalTargetPath.permissionCoordinate("\\\\server\\share\\proj\\a.txt"));
  }

  @Test
  void keepsUnixLiteralCharactersAcrossResolutionAndPermissionCoordinates() {
    String path = LexicalTargetPath.resolve("/demo", "draft\\notes/./title\\");
    assertEquals("/demo/draft\\notes/title\\", path);
    assertEquals("demo/draft\\notes/title\\", LexicalTargetPath.permissionCoordinate(path));
  }

  @Test
  void repeatedUnixRootSlashesPreserveTheResolvedPermissionTarget() {
    String raw = "///demo/draft\\notes/./";
    String resolved = LexicalTargetPath.resolve("/workspace", raw);
    assertEquals("/demo/draft\\notes/", resolved);
    assertEquals(
        LexicalTargetPath.permissionTarget(resolved), LexicalTargetPath.permissionTarget(raw));
  }

  @Test
  void rejectsNonAbsoluteCoordinates() {
    assertThrows(
        IllegalArgumentException.class, () -> LexicalTargetPath.permissionCoordinate("src/a.txt"));
    assertThrows(IllegalArgumentException.class, () -> LexicalTargetPath.permissionCoordinate(""));
    assertThrows(
        IllegalArgumentException.class, () -> LexicalTargetPath.permissionCoordinate("C:a.txt"));
  }
}
