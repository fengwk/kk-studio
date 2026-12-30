package fun.fengwk.kkstudio.platform.harness.access;

/** Composable Harness read projections. Callers must restrict them by authorized Session IDs. */
public final class PublicConversationInputs {
  private PublicConversationInputs() {}

  public static final String SESSIONS = "select id, title as name from harness_session";

  public static final String THREADS =
      """
      select id, session_id, name, created_at from harness_thread
      where kind = 'USER' and parent_thread_id is null and root_thread_id = id
      """;
}
