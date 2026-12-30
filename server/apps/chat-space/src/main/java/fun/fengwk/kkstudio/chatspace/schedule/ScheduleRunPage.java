package fun.fengwk.kkstudio.chatspace.schedule;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** 定时任务派发记录窗口及向更早记录翻页的游标。 */
public record ScheduleRunPage(List<ScheduleRun> items, @Nullable String olderCursor) {

  public ScheduleRunPage {
    items = List.copyOf(items);
  }
}
