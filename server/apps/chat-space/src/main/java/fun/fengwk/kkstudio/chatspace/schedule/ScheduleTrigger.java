package fun.fengwk.kkstudio.chatspace.schedule;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * 持久化的严格触发规则：{@code catchUpMinutes} 必填，{@code 0} 表示显式关闭补跑窗口，绝不与缺省混淆。
 *
 * <p>缺省补跑值只在输入接纳时应用，本记录不施加任何默认值；由 {@code StrictJson} 读写，缺失或 null 的 {@code catchUpMinutes} 一律拒绝。
 */
public record ScheduleTrigger(
    ScheduleTriggerType type,
    @Nullable ScheduleTriggerFrequency frequency,
    @Nullable String localDate,
    @Nullable String time,
    @Nullable String weekday,
    @Nullable Integer minute,
    @Nullable String cron,
    int catchUpMinutes) {

  public ScheduleTrigger {
    Objects.requireNonNull(type, "type");
  }
}
