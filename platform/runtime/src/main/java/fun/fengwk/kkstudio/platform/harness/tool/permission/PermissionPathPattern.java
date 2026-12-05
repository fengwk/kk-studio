package fun.fengwk.kkstudio.platform.harness.tool.permission;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** A compiled gitignore-style permission pattern, evaluated in filesystem-root coordinates. */
public final class PermissionPathPattern {

  private static final Set<String> POSIX_CLASSES =
      Set.of(
          "Lower", "Upper", "Alpha", "Digit", "Alnum", "Punct", "Graph", "Print", "Blank", "Cntrl",
          "XDigit", "Space");

  private final Pattern regex;
  private final boolean basename;
  private final boolean directoryOnly;

  private PermissionPathPattern(Pattern regex, boolean basename, boolean directoryOnly) {
    this.regex = regex;
    this.basename = basename;
    this.directoryOnly = directoryOnly;
  }

  public static PermissionPathPattern of(String pattern) {
    Objects.requireNonNull(pattern, "pattern");
    if (pattern.startsWith("!")) {
      throw new IllegalArgumentException(
          "path permission pattern must not start with '!': \"" + pattern + "\"");
    }
    if (pattern.isBlank() || pattern.startsWith("#")) {
      throw invalid(pattern);
    }

    boolean anchored = pattern.startsWith("/");
    // The two leading slashes of a UNC coordinate are part of its identity.
    String value = anchored && !pattern.startsWith("//") ? pattern.substring(1) : pattern;
    boolean directoryOnly = value.endsWith("/");
    if (directoryOnly) {
      value = value.substring(0, value.length() - 1);
    }
    if (value.isEmpty() || value.equals("/")) {
      throw invalid(pattern);
    }
    try {
      Pattern regex = Pattern.compile(toRegex(value));
      return new PermissionPathPattern(regex, !anchored && value.indexOf('/') < 0, directoryOnly);
    } catch (PatternSyntaxException e) {
      throw invalid(pattern);
    }
  }

  public static void validate(String pattern) {
    of(pattern);
  }

  /** Matches the target or one of its parent directories. */
  public boolean matches(String path, boolean directory) {
    Matcher matcher = regex.matcher(Objects.requireNonNull(path, "path"));
    int limit = path.endsWith("/") ? path.length() - 1 : path.length();
    for (int start = 0; start < limit; ) {
      int slash = path.indexOf('/', start);
      int end = slash < 0 ? limit : slash;
      if (end > start
          && (end < limit || directory || !directoryOnly)
          && matcher.region(basename ? start : 0, end).matches()) {
        return true;
      }
      start = end + 1;
    }
    return false;
  }

  private static String toRegex(String value) {
    StringBuilder regex = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '\\') {
        if (++i >= value.length()) {
          throw new IllegalArgumentException("dangling path-pattern escape");
        }
        regex.append(Pattern.quote(String.valueOf(value.charAt(i))));
      } else if (ch == '*') {
        int start = i;
        while (i + 1 < value.length() && value.charAt(i + 1) == '*') {
          i++;
        }
        boolean globstar = i == start + 1 && (start == 0 || value.charAt(start - 1) == '/');
        if (globstar && i + 1 == value.length()) {
          regex.append("(?s:.+)");
        } else if (globstar && value.charAt(i + 1) == '/') {
          regex.append("(?:[^/]*/)*");
          i++;
        } else {
          regex.append("[^/]*");
        }
      } else if (ch == '?') {
        regex.append("[^/]");
      } else if (ch == '[') {
        i = appendClass(value, i + 1, regex);
      } else {
        regex.append(Pattern.quote(String.valueOf(ch)));
      }
    }
    return regex.toString();
  }

  // Translate glob tokens rather than exposing Java regex escapes or set operators.
  private static int appendClass(String value, int start, StringBuilder regex) {
    regex.append("(?=[^/])[");
    if (start < value.length() && (value.charAt(start) == '!' || value.charAt(start) == '^')) {
      regex.append('^');
      start++;
    }
    for (int i = start; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == ']' && i > start) {
        regex.append(']');
        return i;
      }
      if (ch == '\\') {
        if (++i >= value.length()) {
          break;
        }
        regex.append(Pattern.quote(String.valueOf(value.charAt(i))));
      } else if (ch == '[' && value.startsWith("[:", i)) {
        int end = value.indexOf(":]", i + 2);
        if (end <= i + 2) {
          break;
        }
        String name = value.substring(i + 2, end);
        String property = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        if (name.equals("xdigit")) {
          property = "XDigit";
        }
        if (!name.equals(property.toLowerCase(Locale.ROOT)) || !POSIX_CLASSES.contains(property)) {
          break;
        }
        regex.append("\\p{").append(property).append('}');
        i = end + 1;
      } else if (ch == '-') {
        regex.append('-');
      } else {
        regex.append(Pattern.quote(String.valueOf(ch)));
      }
    }
    throw new IllegalArgumentException("invalid path-pattern character class");
  }

  private static IllegalArgumentException invalid(String pattern) {
    return new IllegalArgumentException(
        "path permission pattern is empty, comment-only or invalid: \"" + pattern + "\"");
  }
}
