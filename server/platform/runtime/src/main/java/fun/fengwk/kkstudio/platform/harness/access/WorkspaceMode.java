package fun.fengwk.kkstudio.platform.harness.access;

/**
 * MANAGED resolves a separate directory per public Thread; EXISTING shares the chosen directory.
 */
public enum WorkspaceMode {
  MANAGED,
  EXISTING
}
