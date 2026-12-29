package fun.fengwk.kkstudio.platform.harness.tool.permission;

import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath.PermissionTarget;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionPathPattern;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单条 permission path pattern 的匹配封装：compile + validate 由公共 {@link PermissionPathPattern} 唯一承担，本类只按
 * pattern 文本缓存编译结果并委托匹配。
 */
final class PermissionPathMatcher {

  private final Map<String, PermissionPathPattern> compiledPatterns = new ConcurrentHashMap<>();

  boolean matches(String pattern, PermissionTarget target) {
    Objects.requireNonNull(pattern, "pattern");
    Objects.requireNonNull(target, "target");
    String path = target.coordinate();
    if (target.windows()) {
      pattern = pattern.toLowerCase(Locale.ROOT);
      path = path.toLowerCase(Locale.ROOT);
    }
    PermissionPathPattern compiled =
        compiledPatterns.computeIfAbsent(pattern, PermissionPathPattern::of);
    return compiled.matches(path, target.directory());
  }
}
