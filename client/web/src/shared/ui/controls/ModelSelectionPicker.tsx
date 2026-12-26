import { useId } from 'react'
import type { ModelDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Select } from '@/shared/ui/controls/Select'
import type { SelectOption } from '@/shared/lib/select-option'
import { variantOptionsFromModel } from '@/shared/lib/model-variant-options'

export function ModelSelectionPicker({
  models,
  modelName,
  variant,
  onModelChange,
  onVariantChange,
  modelLabel,
  variantLabel,
  modelPlaceholder,
  variantPlaceholder,
  variantDisabled = false,
  variantUnavailable = false,
}: {
  models: ModelDTO[]
  modelName: string
  variant: string
  onModelChange: (modelName: string) => void
  onVariantChange: (variant: string) => void
  modelLabel: string
  variantLabel: string
  modelPlaceholder?: string
  variantPlaceholder?: string
  variantDisabled?: boolean
  variantUnavailable?: boolean
}) {
  const { t } = useI18n()
  const modelFieldId = useId()
  const selectedModel = models.find((model) => model.name === modelName)
  const modelMissing = Boolean(modelName) && selectedModel === undefined
  const variants = variantOptionsFromModel(selectedModel)
  const variantMissing = Boolean(variant) && !variants.includes(variant)
  const modelOptions: SelectOption[] = [
    ...(modelMissing
      ? [{
          value: modelName,
          label: `${modelName} · ${t('ai.catalog.form.unavailable')}`,
        }]
      : []),
    ...models
      .filter((model) => model.type === 'MODEL')
      .map((model) => ({ value: model.name, label: model.name })),
  ]
  const variantOptions: SelectOption[] = [
    ...(variantMissing
      ? [{
          value: variant,
          label: `${variant} · ${t('ai.catalog.form.unavailable')}`,
          disabled: variantUnavailable,
        }]
      : []),
    ...variants.map((item) => ({ value: item, label: item })),
  ]

  return (
    <>
      <Select
        id={modelFieldId}
        aria-label={modelLabel}
        value={modelName}
        placeholder={modelPlaceholder}
        options={modelOptions}
        onChange={onModelChange}
      />
      {modelName ? (
        <Select
          aria-label={variantLabel}
          value={variant}
          placeholder={variantPlaceholder}
          options={variantOptions}
          disabled={variantDisabled}
          onChange={onVariantChange}
        />
      ) : null}
    </>
  )
}
