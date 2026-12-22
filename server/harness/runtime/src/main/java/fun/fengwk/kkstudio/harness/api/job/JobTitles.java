package fun.fengwk.kkstudio.harness.api.job;

import java.util.Objects;

/** Canonical display titles for managed jobs. */
public final class JobTitles {
  private JobTitles() {}

  public static String normalize(String title) {
    Objects.requireNonNull(title, "title");
    String normalized = title.replaceAll("(?U)\\s+", " ").strip();
    if (normalized.isEmpty() || normalized.length() > 200) {
      throw new IllegalArgumentException("title must contain 1 to 200 characters");
    }
    return normalized;
  }
}
