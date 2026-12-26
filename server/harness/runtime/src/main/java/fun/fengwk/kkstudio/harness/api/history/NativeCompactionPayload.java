package fun.fengwk.kkstudio.harness.api.history;

/**
 * Driver-reported immutable native compaction audit. This fact neither rewrites history nor grants
 * execution authority.
 */
public record NativeCompactionPayload(
    String trigger, Long preTokens, Long postTokens, Long cumulativeDroppedTokens, Long durationMs)
    implements EntryPayload {

  /** trigger 的字符上限。 */
  public static final int TRIGGER_MAX_LENGTH = 64;

  public NativeCompactionPayload {
    text(trigger, TRIGGER_MAX_LENGTH);
    count(preTokens);
    count(postTokens);
    count(cumulativeDroppedTokens);
    count(durationMs);
  }

  private static void text(String value, int limit) {
    if (value == null
        || value.isBlank()
        || !value.equals(value.strip())
        || value.length() > limit) {
      throw new IllegalArgumentException("invalid native compaction text");
    }
  }

  private static void count(Long value) {
    if (value != null && value < 0) {
      throw new IllegalArgumentException("native compaction counts must be nonnegative");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.NATIVE_COMPACTION;
  }
}
