package fun.fengwk.kkstudio.harness.api.compaction;

/**
 * Whether a compaction coordination span creates a portable summary or records native host
 * compaction.
 */
public enum CompactionMode {
  SUMMARY,
  NATIVE
}
