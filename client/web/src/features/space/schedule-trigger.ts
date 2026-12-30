import type { ScheduleTriggerDTO } from '@/shared/api/generated/contracts'
import type { useI18n } from '@/shared/i18n'

export const weekdays = [
  ['MONDAY', 'space.scheduleWeekdayMonday'], ['TUESDAY', 'space.scheduleWeekdayTuesday'],
  ['WEDNESDAY', 'space.scheduleWeekdayWednesday'], ['THURSDAY', 'space.scheduleWeekdayThursday'],
  ['FRIDAY', 'space.scheduleWeekdayFriday'], ['SATURDAY', 'space.scheduleWeekdaySaturday'],
  ['SUNDAY', 'space.scheduleWeekdaySunday'],
] as const

export function repeatTrigger(frequency: NonNullable<ScheduleTriggerDTO['frequency']>, catchUpMinutes = 10): ScheduleTriggerDTO {
  if (frequency === 'HOURLY') return { type: 'REPEAT', frequency, minute: 0, catchUpMinutes }
  if (frequency === 'CRON') return { type: 'REPEAT', frequency, cron: '0 * * * *', catchUpMinutes }
  return { type: 'REPEAT', frequency, time: '09:00', catchUpMinutes, ...(frequency === 'WEEKLY' ? { weekday: 'MONDAY' } : {}) }
}

export function formatTrigger(trigger: ScheduleTriggerDTO, t: ReturnType<typeof useI18n>['t']) {
  const time = trigger.time ?? ''
  if (trigger.type === 'ONCE') return t('space.scheduleOnceFormat', { date: trigger.localDate ?? '', time })
  switch (trigger.frequency) {
    case 'DAILY': return t('space.scheduleDailyFormat', { time })
    case 'WEEKDAYS': return t('space.scheduleWeekdaysFormat', { time })
    case 'WEEKLY': {
      const weekdayKey = weekdays.find(([day]) => day === trigger.weekday)?.[1]
      return t('space.scheduleWeeklyFormat', { weekday: weekdayKey ? t(weekdayKey) : '', time })
    }
    case 'HOURLY': return t('space.scheduleHourlyFormat', { minute: String(trigger.minute ?? 0).padStart(2, '0') })
    case 'CRON': return t('space.scheduleCronFormat', { expression: trigger.cron ?? '' })
    default: return ''
  }
}
