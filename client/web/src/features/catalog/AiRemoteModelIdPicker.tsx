import { useState } from 'react'
import { agentService } from '@/shared/api/agent-service'
import { ApiError, apiErrorDetail } from '@/shared/api/client'
import { errorDetailMessage } from '@/shared/lib/user-facing-error'
import { Button } from '@/shared/ui/controls/Button'
import { useI18n } from '@/shared/i18n'
import './ai-remote-model-id-picker.css'

type LoadState =
  | { status: 'idle' }
  | { status: 'loading' }
  | { status: 'loaded'; ids: string[] }
  | { status: 'failed'; message: string }

function failureMessage(error: unknown): string {
  if (error instanceof ApiError) {
    const detail = apiErrorDetail(error)
    return detail == null ? error.message : `${error.message} ${detail}`
  }
  return errorDetailMessage(error) ?? String(error)
}

/**
 * 从已保存的 Provider 拉取上游模型 ID，填充给 Model ID 输入框关联的 datalist。
 * 结果只属于拉取时的 Provider；切换 Provider 后需要重新拉取。
 */
export function RemoteModelIdPicker(props: { listId: string; providerName: string }) {
  return <ProviderModelIds key={props.providerName} {...props} />
}

function ProviderModelIds({ listId, providerName }: { listId: string; providerName: string }) {
  const { t } = useI18n()
  const [current, setState] = useState<LoadState>({ status: 'idle' })

  async function fetchIds() {
    setState({ status: 'loading' })
    try {
      const ids = await agentService.listRemoteModels(providerName)
      setState({ status: 'loaded', ids })
    } catch (error) {
      setState({ status: 'failed', message: failureMessage(error) })
    }
  }

  return (
    <div className="remote-model-ids">
      <Button
        variant="secondary"
        disabled={!providerName || current.status === 'loading'}
        onClick={() => void fetchIds()}
      >
        {current.status === 'loading'
          ? t('ai.catalog.form.remoteModelsLoading')
          : t('ai.catalog.form.remoteModelsFetch')}
      </Button>
      {current.status === 'loaded' ? (
        <span className="inline-hint" role="status">
          {current.ids.length === 0
            ? t('ai.catalog.form.remoteModelsEmpty')
            : t(
              current.ids.length === 1
                ? 'ai.catalog.form.remoteModelsLoaded.one'
                : 'ai.catalog.form.remoteModelsLoaded.other',
              { count: current.ids.length },
            )}
        </span>
      ) : null}
      {current.status === 'failed' ? (
        <span className="field-error" role="alert">
          {current.message}
        </span>
      ) : null}
      <datalist id={listId}>
        {current.status === 'loaded'
          ? current.ids.map((id) => <option key={id} value={id} />)
          : null}
      </datalist>
    </div>
  )
}
