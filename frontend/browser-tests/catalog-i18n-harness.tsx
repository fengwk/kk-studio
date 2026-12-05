import { Button } from '@/shared/ui/controls/Button'
import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { useI18n, setLocale } from '@/shared/i18n'
import { ModelForm } from '@/features/catalog/AiModelResourceForm'
import { emptyModelDraft } from '@/features/catalog/ai-model-draft-codec'
import type { ModelDraft } from '@/features/catalog/ai-console-types'

setLocale('zh-CN')

export function ModelFormDemo() {
  const [draft, setDraft] = useState<ModelDraft>({
    ...emptyModelDraft(),
    name: 'demo-model',
    modelId: 'demo-id',
    providerName: 'openai',
  })

  return (
    <div style={{ padding: '24px', maxWidth: '840px', margin: '0 auto' }}>
      <h2>Model Form Demo</h2>
      <ModelForm
        draft={draft}
        mode="create"
        providers={[
          {
            id: '00000000-0000-4000-8000-000000003001',
            name: 'openai',
            description: null,
            providerType: 'openai',
            promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
            baseUrl: null,
            credential: { configured: true },
            modelCallTimeoutMillis: '1800000',
            modelCallIdleTimeoutMillis: '120000',
            modelHttpRetryStatusCodes: null,
            version: '1',
            createdAt: 0,
            updatedAt: 0,
          },
        ]}
        onChange={setDraft}
      />
    </div>
  )
}

export function HarnessApp() {
  const { locale, setLocale } = useI18n()
  return (
    <>
      <div style={{ borderBottom: '1px solid #2d3732', padding: '12px 24px', display: 'flex', gap: '12px', alignItems: 'center' }}>
        <Button
          type="button"
          id="toggle-locale-btn"
          variant="secondary"
          onClick={() => setLocale(locale === 'zh-CN' ? 'en-US' : 'zh-CN')}
        >
          Locale: {locale} (Click to switch)
        </Button>
        <Button type="button" id="tab-model-btn" variant="primary">Model Form</Button>
      </div>
      <main><ModelFormDemo /></main>
    </>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(<HarnessApp />)
}
