package fun.fengwk.kkstudio.harness.tool;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 目标绝对路径的纯词法运算：不读取 Backend 本机工作目录、HOME 或文件系统。
 *
 * <p>文件工具只接受绝对路径，因此 permission path 规则的匹配坐标是 filesystem-root 坐标：Unix 绝对路径去掉 root 前缀（{@code
 * /srv/proj/a.ts} → {@code srv/proj/a.ts}），Windows drive 与 UNC 绝对路径保留 root-qualified 形态（{@code
 * C:/proj/a.ts}、{@code //server/share/proj/a.ts}）。这样 gitignore 语义里无内部分隔符的 pattern 仍按任意层级匹配，带内部分隔符的
 * pattern 锚定 filesystem root。
 *
 * <p>本类只做分隔符归一（统一为 {@code '/'}）、词法 {@code .}/{@code ..} 折叠与 root 识别；所有输出都使用 {@code '/'} 分隔，供
 * gitignore pattern 匹配。其他 URI scheme 和 drive-relative 形态不被当作路径坐标。
 */
public final class LexicalTargetPath {

  private LexicalTargetPath() {}

  /** 以冻结的绝对目录解析路径，不读取本机文件系统或进程目录。 URI 保持原文；相对路径沿用基准目录的分隔符语义。 */
  public static String resolve(String base, String value) {
    if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("path must not be blank or contain NUL");
    }
    if (value.matches("[A-Za-z][A-Za-z0-9+.-]*://.*")
        && !(value.length() >= 3
            && Character.isLetter(value.charAt(0))
            && value.charAt(1) == ':')) {
      return value;
    }
    if (isDriveRelative(value) || (value.startsWith("\\") && !value.startsWith("\\\\"))) {
      throw new IllegalArgumentException("ambiguous Windows path: " + value);
    }
    if (base == null || base.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("base must be an absolute path");
    }
    Root baseRoot = resolutionRoot(base);
    if (baseRoot == null) {
      throw new IllegalArgumentException("base must be an absolute path");
    }
    Root absolute = resolutionRoot(value);
    if (absolute != null) {
      return withDirectoryHint(
          absolute.prefix() + fold(absolute.rest()), value, !"/".equals(absolute.prefix()));
    }
    boolean windows = !"/".equals(baseRoot.prefix());
    String relative = windows ? unify(value) : value;
    return withDirectoryHint(
        baseRoot.prefix() + fold(baseRoot.rest() + "/" + relative), value, windows);
  }

  private static boolean isDriveRelative(String value) {
    return value.length() >= 2
        && Character.isLetter(value.charAt(0))
        && value.charAt(1) == ':'
        && (value.length() == 2 || (value.charAt(2) != '/' && value.charAt(2) != '\\'));
  }

  private static Root resolutionRoot(String value) {
    // Three or more leading slashes are Unix root, not UNC. Preserve Unix literal backslashes.
    if (value.startsWith("/") && (!value.startsWith("//") || value.startsWith("///"))) {
      return new Root("/", value.substring(1));
    }
    if (value.startsWith("\\") && !value.startsWith("\\\\")) {
      return null;
    }
    return Root.detectWindows(unify(value));
  }

  private static String withDirectoryHint(String resolved, String original, boolean windows) {
    return hasDirectoryHint(original, windows) && !resolved.endsWith("/")
        ? resolved + "/"
        : resolved;
  }

  private static boolean hasDirectoryHint(String value, boolean windows) {
    return value.endsWith("/") || (windows && value.endsWith("\\"));
  }

  /** 该文本是否是受支持的绝对文件路径形态（Unix root、Windows drive 或 UNC）。 */
  public static boolean isAbsolute(String value) {
    return value != null && value.indexOf('\0') < 0 && resolutionRoot(value) != null;
  }

  /**
   * 词法计算 filesystem-root 坐标：分隔符统一为 {@code '/'}，折叠 {@code .} 与 {@code ..}（不越出 root），Unix 去掉 root 前缀，
   * Windows drive/UNC 保留 root-qualified 形态。
   *
   * @throws IllegalArgumentException 输入为空白或不是绝对路径
   */
  public static String permissionCoordinate(String value) {
    return permissionTarget(value).coordinate();
  }

  /** 从与执行路径相同的 root 解析中同时提取匹配坐标、目录提示和平台。 */
  public static PermissionTarget permissionTarget(String value) {
    Root root = value == null || value.indexOf('\0') >= 0 ? null : resolutionRoot(value);
    if (root == null) {
      throw new IllegalArgumentException("path must be an absolute path: " + value);
    }
    String folded = fold(root.rest());
    // Unix 只有一个 root：坐标相对 filesystem root。Windows drive/UNC 有多个 root：保留 root-qualified 前缀以免丢失盘符/主机。
    boolean windows = !"/".equals(root.prefix());
    return new PermissionTarget(
        windows ? root.prefix() + folded : folded, hasDirectoryHint(value, windows), windows);
  }

  public record PermissionTarget(String coordinate, boolean directory, boolean windows) {}

  private static String unify(String value) {
    return value.indexOf('\\') < 0 ? value : value.replace('\\', '/');
  }

  private static String fold(String rest) {
    Deque<String> folded = new ArrayDeque<>();
    for (String segment : segments(rest)) {
      if (segment.isEmpty() || ".".equals(segment)) {
        continue;
      }
      if ("..".equals(segment)) {
        if (!folded.isEmpty()) {
          folded.removeLast();
        }
        continue;
      }
      folded.addLast(segment);
    }
    return String.join("/", folded);
  }

  private static String[] segments(String value) {
    if (value == null || value.isEmpty()) {
      return new String[0];
    }
    return value.split("/", -1);
  }

  /** 绝对路径的 root 前缀：Unix 为 {@code "/"}，Windows 为 {@code C:/} 或 {@code //server/share/}。 */
  private record Root(String prefix, String rest) {

    private static Root detectWindows(String unified) {
      if (unified.isEmpty()) {
        return null;
      }
      if (unified.startsWith("//")) {
        String remainder = unified.substring(2);
        String[] parts = remainder.split("/", -1);
        if (parts.length < 2 || parts[0].isBlank() || parts[1].isBlank()) {
          return null;
        }
        String prefix = "//" + parts[0] + "/" + parts[1] + "/";
        StringBuilder rest = new StringBuilder();
        for (int index = 2; index < parts.length; index++) {
          rest.append(parts[index]).append('/');
        }
        if (rest.length() > 0) {
          rest.setLength(rest.length() - 1);
        }
        return new Root(prefix, rest.toString());
      }
      if (unified.length() >= 2
          && Character.isLetter(unified.charAt(0))
          && unified.charAt(1) == ':') {
        if (unified.length() == 2 || unified.charAt(2) != '/') {
          return null;
        }
        return new Root(
            Character.toUpperCase(unified.charAt(0)) + ":/",
            unified.length() > 3 ? unified.substring(3) : "");
      }
      return null;
    }
  }
}
