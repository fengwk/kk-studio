import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ModelSelectionPicker } from '@/shared/ui/controls/ModelSelectionPicker'
import type { ModelDTO } from '@/shared/api/generated/contracts'

const models: ModelDTO[] = [
  {
    id: '3729813504000000001',
    type: 'MODEL',
    name: 'solo',
    providerName: 'provider',
    modelId: 'solo',
    description: null,
    config: {
      limit: { context: 1000, output: 100 },
      abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
      pricing: { base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null }, rules: [], changes: [] },
      variants: [{ id: 'quick', promptCacheRetention: 'NONE' }],
      defaultVariant: 'quick',
    },
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  },
  {
    id: '3729813504000000002',
    type: 'GROUP',
    name: 'group',
    description: null,
    group: { members: [], fallbackStatusCodes: [], cooldownSeconds: 0 },
    config: {
      limit: { context: 1000, output: 100 },
      abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
      pricing: { base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null }, rules: [], changes: [] },
      variants: [],
      defaultVariant: '',
    },
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  },
]

describe('ModelSelectionPicker', () => {
  it('lists single models only and renders variant choices once a model is chosen', () => {
    const onVariantChange = vi.fn()
    const { rerender } = render(
      <ModelSelectionPicker
        models={models}
        modelName=""
        variant=""
        modelLabel="Model"
        variantLabel="Variant"
        onModelChange={() => {}}
        onVariantChange={onVariantChange}
      />,
    )
    expect(screen.queryByRole('button', { name: 'Variant' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Model' }))
    expect(screen.getByRole('option', { name: 'solo' })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: 'group' })).not.toBeInTheDocument()

    rerender(
      <ModelSelectionPicker
        models={models}
        modelName="solo"
        variant="quick"
        modelLabel="Model"
        variantLabel="Variant"
        onModelChange={() => {}}
        onVariantChange={onVariantChange}
      />,
    )
    fireEvent.click(screen.getByRole('button', { name: 'Variant' }))
    fireEvent.click(screen.getByRole('option', { name: 'quick' }))
    expect(onVariantChange).toHaveBeenCalledWith('quick')
  })

  it('marks unavailable model or variant options and honors variantDisabled', () => {
    render(
      <ModelSelectionPicker
        models={models}
        modelName="missing-model"
        variant="missing-variant"
        modelLabel="Model"
        variantLabel="Variant"
        variantDisabled
        variantUnavailable
        onModelChange={() => {}}
        onVariantChange={() => {}}
      />,
    )
    expect(screen.getByRole('button', { name: 'Model' })).toHaveTextContent('missing-model · 不可用')
    expect(screen.getByRole('button', { name: 'Variant' })).toBeDisabled()
  })

  it('focuses a valid replacement for a missing variant without committing it', () => {
    const onVariantChange = vi.fn()
    render(<ModelSelectionPicker models={models} modelName="solo" variant="old" variantUnavailable
      modelLabel="Model" variantLabel="Variant" onModelChange={vi.fn()} onVariantChange={onVariantChange} />)
    fireEvent.click(screen.getByRole('button', { name: 'Variant' }))
    expect(screen.getByRole('option', { name: 'old · 不可用' })).toBeDisabled()
    const replacement = screen.getByRole('option', { name: 'quick' })
    expect(replacement).toHaveFocus()
    expect(onVariantChange).not.toHaveBeenCalled()
    fireEvent.click(replacement)
    expect(onVariantChange).toHaveBeenCalledExactlyOnceWith('quick')
  })
})
