package fun.fengwk.kkstudio.chatspace.schedule;

/** 重复排期频率领域枚举，与持久化 JSON 和 Web 枚举取值一致。 */
public enum ScheduleTriggerFrequency {
  DAILY,
  WEEKDAYS,
  WEEKLY,
  HOURLY,
  CRON
}
