package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;

/** 尚未冻结的直接子任务所属线程；包括本地运行的后台等待。 */
final class LiveJobThreads {
  private LiveJobThreads() {}

  static final String SQL =
      """
      select parent_thread_id as thread_id from harness_thread_join
      where terminal_entry_id is null and superseded_by_invocation_id is null
      union
      %s
      """
          .formatted(LocalActiveRoots.WAITING_THREADS_SQL);
}
