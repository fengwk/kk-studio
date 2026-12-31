package fun.fengwk.kkstudio.platform.catalog.skill;

/**
 * Canonical shape of a skill name; this does not check whether the skill exists.
 *
 * <p>Names are compared exactly: internal spaces, punctuation, case, and Unicode are preserved.
 */
public final class SkillNames {

  private static final int MAX_CODE_POINTS = 128;

  private SkillNames() {}

  public static String require(String value) {
    if (value == null) {
      throw new IllegalArgumentException("skill name is required");
    }
    if (!value.equals(value.strip())) {
      throw new IllegalArgumentException("skill name must not have surrounding whitespace");
    }
    int codePoints = value.codePointCount(0, value.length());
    if (codePoints < 1 || codePoints > MAX_CODE_POINTS) {
      throw new IllegalArgumentException(
          "skill name must be 1-" + MAX_CODE_POINTS + " Unicode code points");
    }
    value
        .codePoints()
        .forEach(
            codePoint -> {
              if (isForbidden(codePoint)) {
                throw new IllegalArgumentException(
                    "skill name must not contain control characters or line breaks");
              }
            });
    return value;
  }

  private static boolean isForbidden(int codePoint) {
    if (Character.isISOControl(codePoint)) {
      return true;
    }
    int type = Character.getType(codePoint);
    return type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
  }
}
