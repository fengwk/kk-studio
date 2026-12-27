import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Plus, X } from 'lucide-react'
import { useId } from 'react'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { inputLimits } from '@/shared/api/generated/contracts'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { sanitizeDecimalInput, sanitizeIntegerInput } from '@/shared/lib/numeric-input'
import {
  createPricingDraftKey,
  findPricingTtlRowIssues,
  type PricingTtlRow,
  type PricingTtlRowIssue,
} from '@/features/catalog/model-pricing-draft'
import './ai-pricing.css'

const ISSUE_KEYS: Record<PricingTtlRowIssue, TranslationKey> = {
  invalidSeconds: 'ai.catalog.form.pricingTtlInvalid',
  duplicateSeconds: 'ai.catalog.form.pricingTtlDuplicate',
  rateRequired: 'ai.catalog.form.pricingRateRequired',
}

/**
 * TTL 缓存写入价行编辑器。行以 draftKey 稳定受控，新增行从空白开始，
 * 使空白价、非法秒数与重复秒数都能就地提示，而不是被静默合并或丢弃。
 */
export function PricingTtlInputs({ rows, onChange }: {
  rows: PricingTtlRow[]
  onChange: (rows: PricingTtlRow[]) => void
}) {
  const { t } = useI18n()
  const errorIdBase = `pricing-ttl-error-${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`
  const issues = findPricingTtlRowIssues(rows)
  const limitReached = rows.length >= inputLimits.pricingRules
  const updateRow = (draftKey: string, patch: Partial<PricingTtlRow>) => {
    onChange(rows.map((row) => (row.draftKey === draftKey ? { ...row, ...patch } : row)))
  }
  return (
    <>
      {rows.map((row) => {
        const issue = issues[row.draftKey]
        const errorId = issue ? `${errorIdBase}-${row.draftKey}` : undefined
        return (
          <div className="pricing-plan-row" key={row.draftKey}>
            <div className="pricing-ttl-row">
              <label className="form-group">
                <FieldLabel required>{t('ai.catalog.form.pricingTtlSeconds')}</FieldLabel>
                <TextInput
                  inputMode="numeric"
                  aria-label={t('ai.catalog.form.pricingTtlSeconds')}
                  aria-describedby={errorId}
                  value={row.seconds}
                  invalid={issue === 'invalidSeconds' || issue === 'duplicateSeconds'}
                  onChange={(event) => updateRow(row.draftKey, { seconds: sanitizeIntegerInput(event.target.value) })} />
              </label>
              <label className="form-group">
                <FieldLabel required>{t('ai.catalog.form.cacheWritePrice')}</FieldLabel>
                <TextInput
                  inputMode="decimal"
                  aria-label={t('ai.catalog.form.cacheWritePrice')}
                  aria-describedby={errorId}
                  value={row.rate}
                  placeholder={t('ai.catalog.form.pricingUnpriced')}
                  invalid={issue === 'rateRequired'}
                  onChange={(event) => updateRow(row.draftKey, { rate: sanitizeDecimalInput(event.target.value) })} />
              </label>
              <IconButton label={t('ai.catalog.form.removePricingRule')} danger
                onClick={() => onChange(rows.filter((candidate) => candidate.draftKey !== row.draftKey))}><X size={16} aria-hidden="true" /></IconButton>
            </div>
            {issue ? <FieldError id={errorId} role="alert">{t(ISSUE_KEYS[issue])}</FieldError> : null}
          </div>
        )
      })}
      {limitReached ? <p className="inline-hint">{t('ai.catalog.form.pricingTtlLimit', { max: inputLimits.pricingRules })}</p> : null}
      <Button
        type="button"
        variant="secondary"
        disabled={limitReached}
        onClick={() => onChange([...rows, { draftKey: createPricingDraftKey(), seconds: '', rate: '' }])}>
        <Plus aria-hidden="true" />{t('ai.catalog.form.addPricingTtl')}
      </Button>
    </>
  )
}
