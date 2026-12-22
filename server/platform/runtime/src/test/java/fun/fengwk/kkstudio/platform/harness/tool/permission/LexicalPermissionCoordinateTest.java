package fun.fengwk.kkstudio.platform.harness.tool.permission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionPathPattern;

class LexicalPermissionCoordinateTest {
  @Test
  void matchesPatternsAgainstRootCoordinates() {
    String unix = LexicalTargetPath.permissionCoordinate("/srv/proj/a.txt");
    assertTrue(PermissionPathPattern.of("srv/proj/**").matches(unix, false));
    assertTrue(PermissionPathPattern.of("/srv/proj/**").matches(unix, false));
    assertTrue(PermissionPathPattern.of("**/a.txt").matches(unix, false));
    assertTrue(PermissionPathPattern.of("a.txt").matches(unix, false));
    // 带内部分隔符的 pattern 锚定 filesystem root，`proj/**` 不命中 `srv/proj/a.txt`。
    assertFalse(PermissionPathPattern.of("proj/**").matches(unix, false));

    String windows = LexicalTargetPath.permissionCoordinate("C:/repo/a.txt");
    assertTrue(PermissionPathPattern.of("C:/repo/**").matches(windows, false));
    assertTrue(PermissionPathPattern.of("**/a.txt").matches(windows, false));
    assertFalse(PermissionPathPattern.of("repo/**").matches(windows, false));

    String unc = LexicalTargetPath.permissionCoordinate("//server/share/repo/a.txt");
    assertTrue(PermissionPathPattern.of("//server/share/**").matches(unc, false));
  }
}
