import { expect, it } from 'vitest'
import { setLocale, translate } from '@/shared/i18n'
import { formatTrigger, repeatTrigger, weekdays } from './schedule-trigger'

it.each([
  ['DAILY', { time: '09:00' }, 'Daily 09:00'],
  ['WEEKDAYS', { time: '09:00' }, 'Weekdays 09:00'],
  ['WEEKLY', { time: '09:00', weekday: 'MONDAY' }, 'Weekly Monday 09:00'],
  ['HOURLY', { minute: 0 }, 'Hourly :00'],
  ['CRON', { cron: '0 * * * *' }, 'Cron 0 * * * *'],
] as const)('uses only the fields required for %s and formats the same trigger in the list', (frequency, fields, label) => {
  setLocale('en-US')
  const trigger = repeatTrigger(frequency)
  expect(trigger).toEqual({ type: 'REPEAT', frequency, catchUpMinutes: 10, ...fields })
  expect(formatTrigger(trigger, translate)).toBe(label)
  expect(repeatTrigger(frequency, 0).catchUpMinutes).toBe(0)
})

it('uses the same weekday order and localized names in the picker and summary', () => {
  setLocale('zh-CN')
  expect(weekdays.map(([day, key]) => [day, translate(key)])).toEqual([
    ['MONDAY', '星期一'], ['TUESDAY', '星期二'], ['WEDNESDAY', '星期三'], ['THURSDAY', '星期四'],
    ['FRIDAY', '星期五'], ['SATURDAY', '星期六'], ['SUNDAY', '星期日'],
  ])
  expect(formatTrigger({ ...repeatTrigger('WEEKLY'), weekday: 'SUNDAY', time: '20:15' }, translate)).toBe('每周 星期日 20:15')
  expect(formatTrigger({ type: 'ONCE', localDate: '2027-01-09', time: '23:45' }, translate)).toBe('2027-01-09 23:45')
  expect(formatTrigger({ type: 'REPEAT' }, translate)).toBe('')
})
