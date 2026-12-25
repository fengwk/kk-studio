package fun.fengwk.kkstudio.harness.api.job;

import java.util.Objects;

/** Length and canonical form of the title and activity shown for a managed job. */
public final class JobTitles {
  private static final int MAX_LENGTH = 200;

  private JobTitles() {}

  public static boolean withinLimit(String value) {
    Objects.requireNonNull(value, "value");
    return value.codePointCount(0, value.length()) <= MAX_LENGTH;
  }

  public static String truncate(String value) {
    Objects.requireNonNull(value, "value");
    if (withinLimit(value)) {
      return value;
    }
    return value.substring(0, value.offsetByCodePoints(0, MAX_LENGTH));
  }

  public static String normalize(String title) {
    Objects.requireNonNull(title, "title");
    String normalized = title.replaceAll("(?U)\\s+", " ").strip();
    if (normalized.isEmpty() || !withinLimit(normalized)) {
      throw new IllegalArgumentException("title must contain 1 to 200 characters");
    }
    return normalized;
  }

  public static void requireTitle(String title) {
    if (title == null || title.isBlank() || !withinLimit(title)) {
      throw new IllegalArgumentException("title must be nonblank and at most 200 characters");
    }
  }

  public static void requireActivity(String activity) {
    if (activity != null && !withinLimit(activity)) {
      throw new IllegalArgumentException("activity must be at most 200 characters");
    }
  }
}
