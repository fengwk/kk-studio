import type { ScheduleTriggerDTO } from '@/shared/api/generated/contracts'
import type { useI18n } from '@/shared/i18n'

export const weekdays = [
  ['MONDAY', 'chatSpace.scheduleWeekdayMonday'], ['TUESDAY', 'chatSpace.scheduleWeekdayTuesday'],
  ['WEDNESDAY', 'chatSpace.scheduleWeekdayWednesday'], ['THURSDAY', 'chatSpace.scheduleWeekdayThursday'],
  ['FRIDAY', 'chatSpace.scheduleWeekdayFriday'], ['SATURDAY', 'chatSpace.scheduleWeekdaySaturday'],
  ['SUNDAY', 'chatSpace.scheduleWeekdaySunday'],
] as const

export function repeatTrigger(frequency: NonNullable<ScheduleTriggerDTO['frequency']>, catchUpMinutes = 10): ScheduleTriggerDTO {
  if (frequency === 'HOURLY') return { type: 'REPEAT', frequency, minute: 0, catchUpMinutes }
  if (frequency === 'CRON') return { type: 'REPEAT', frequency, cron: '0 * * * *', catchUpMinutes }
  return { type: 'REPEAT', frequency, time: '09:00', catchUpMinutes, ...(frequency === 'WEEKLY' ? { weekday: 'MONDAY' } : {}) }
}

export function formatTrigger(trigger: ScheduleTriggerDTO, t: ReturnType<typeof useI18n>['t']) {
  const time = trigger.time ?? ''
  if (trigger.type === 'ONCE') return t('chatSpace.scheduleOnceFormat', { date: trigger.localDate ?? '', time })
  switch (trigger.frequency) {
    case 'DAILY': return t('chatSpace.scheduleDailyFormat', { time })
    case 'WEEKDAYS': return t('chatSpace.scheduleWeekdaysFormat', { time })
    case 'WEEKLY': {
      const weekdayKey = weekdays.find(([day]) => day === trigger.weekday)?.[1]
      return t('chatSpace.scheduleWeeklyFormat', { weekday: weekdayKey ? t(weekdayKey) : '', time })
    }
    case 'HOURLY': return t('chatSpace.scheduleHourlyFormat', { minute: String(trigger.minute ?? 0).padStart(2, '0') })
    case 'CRON': return t('chatSpace.scheduleCronFormat', { expression: trigger.cron ?? '' })
    default: return ''
  }
}
