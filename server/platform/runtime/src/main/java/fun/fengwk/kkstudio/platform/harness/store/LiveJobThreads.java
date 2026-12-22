package fun.fengwk.kkstudio.platform.harness.store;

/** 尚未冻结的直接子任务所属线程；当前 Driver 没有私有等待运行。 */
final class LiveJobThreads {
  private LiveJobThreads() {}

  static final String SQL =
      """
      select parent_thread_id as thread_id from harness_thread_join
      where terminal_entry_id is null and superseded_by_invocation_id is null
      """;
}
