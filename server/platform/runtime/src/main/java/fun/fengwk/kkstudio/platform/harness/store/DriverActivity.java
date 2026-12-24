package fun.fengwk.kkstudio.platform.harness.store;

import java.util.List;
import java.util.UUID;

/** 各 Driver 私有表中仍有活动的执行根与等待后台任务的线程。 */
public interface DriverActivity {

  /** 按游标分页返回当前仍有活动的执行根。 */
  List<UUID> activeRootsAfter(UUID after, int limit);

  /** 返回一列 {@code thread_id} 的子查询，供公共撤权查询拼入同一语句。 */
  String waitingThreadsSql();
}
