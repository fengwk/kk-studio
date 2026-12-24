package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/** 尚未冻结的直接子任务所属线程；包括各 Driver 报告的本地运行后台等待。 */
@Component
public final class LiveJobThreads {
  private static final String BASE_SQL =
      """
      select parent_thread_id as thread_id from harness_thread_join
      where terminal_entry_id is null
      union
      select thread_id from harness_shell_job where status in ('READY', 'RUNNING')
      """;

  private final String sql;

  public LiveJobThreads(List<DriverActivity> activities) {
    this.sql =
        BASE_SQL
            + activities.stream()
                .map(activity -> "union\n" + activity.waitingThreadsSql() + "\n")
                .collect(Collectors.joining());
  }

  public String sql() {
    return sql;
  }
}
