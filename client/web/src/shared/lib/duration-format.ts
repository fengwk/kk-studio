import { translate } from '@/shared/i18n'

/** 毫秒时长：整秒按秒显示，其余保留毫秒。 */
export function formatDurationMillis(value: number | string | null | undefined): string {
  if (value == null || value === '') {
    return translate('ai.catalog.card.emptyValue')
  }
  const millis = Number(value)
  if (!Number.isFinite(millis)) {
    return String(value)
  }
  return millis % 1000 === 0
    ? translate('ai.catalog.card.seconds', { value: millis / 1000 })
    : translate('ai.catalog.card.milliseconds', { value: millis })
}
