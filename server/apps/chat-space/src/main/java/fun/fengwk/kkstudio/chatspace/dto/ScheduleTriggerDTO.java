package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;

/** Web 定时任务触发输入/输出结构。{@code catchUpMinutes} 缺省值为 null，只在服务接纳输入时应用 10 分钟默认值；存储值不使用本 DTO。 */
public record ScheduleTriggerDTO(
    ScheduleTriggerType type,
    @Nullable ScheduleTriggerFrequency frequency,
    @Nullable String localDate,
    @Nullable String time,
    @Nullable String weekday,
    @Nullable Integer minute,
    @Nullable String cron,
    @Nullable Integer catchUpMinutes) {}
