import { describe, expect, it } from 'vitest'
import { emptyAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import { emptyModelGroupDraft } from '@/features/catalog/ai-model-group-draft-codec'
import { emptyModelDraft } from '@/features/catalog/ai-model-draft-codec'
import { buildResourceSubmitPlan } from '@/features/catalog/ai-resource-editor-submit-plans'
import { emptyProviderDraft } from '@/features/catalog/ai-provider-draft-codec'

function drafts() {
  return {
    providerDraft: emptyProviderDraft(),
    modelDraft: emptyModelDraft(),
    modelGroupDraft: emptyModelGroupDraft(),
    agentDraft: emptyAgentDraft(),
  }
}

describe('ai-resource-editor-submit-plans', () => {
  it('keeps the edit Model PUT target at the original logical name while placing renamed name in update data', () => {
    const plan = buildResourceSubmitPlan(
      {
        kind: 'model',
        mode: 'edit', resourceKind: 'MODEL', name: 'original-model',
        expectedVersion: '7',
      },
      {
        ...drafts(),
        modelDraft: {
          ...emptyModelDraft({ name: 'unrelated-provider' }),
          providerName: 'unrelated-provider',
          name: 'renamed-model',
          modelId: 'unrelated-wire-model',
          variants: emptyModelDraft().variants.map((variant) => ({ ...variant, promptCacheRetention: 'SHORT' })),
        },
      },
    )

    expect(plan).toMatchObject({
      kind: 'model',
      mode: 'edit', name: 'original-model',
      data: { expectedVersion: '7', name: 'renamed-model' },
    })
    if (plan.kind !== 'model' || plan.mode !== 'edit') return
    expect(plan.data).toHaveProperty('type', 'MODEL')
    // PUT 整体替换：Provider 是必填属性而不是路径身份。
    expect(plan.data).toHaveProperty('providerName', 'unrelated-provider')
    expect(plan.data.name).toBe('renamed-model')
  })

  it('puts the edited Agent model in the update body', () => {
    const plan = buildResourceSubmitPlan(
      {
        kind: 'agent',
        mode: 'edit',
        id: 'assistant-id',
        name: 'assistant',
        expectedVersion: '8',
      },
      {
        ...drafts(),
        agentDraft: {
          ...emptyAgentDraft(),
          name: 'assistant',
          defaultModelId: '00000000-0000-4000-8000-000000000001',
          description: 'updated description',
          allowDelegation: true,
        },
      },
    )

    expect(plan).toMatchObject({
      kind: 'agent',
      mode: 'edit',
      id: 'assistant-id',
      data: {
        expectedVersion: '8',
        description: 'updated description',
        driver: 'builtin',
        defaultModelId: '00000000-0000-4000-8000-000000000001',
        allowDelegation: true,
      },
    })
    if (plan.kind !== 'agent' || plan.mode !== 'edit') return
    expect(plan.data).not.toHaveProperty('type')
    expect(buildResourceSubmitPlan(
      { kind: 'agent', mode: 'create' },
      { ...drafts(), agentDraft: { ...emptyAgentDraft(), name: 'local', driver: 'local', environmentId: '00000000-0000-4000-8000-000000000009', runtime: 'claude', allowDelegation: true } },
    )).toMatchObject({ kind: 'agent', mode: 'create', data: { allowDelegation: true } })
  })

})
