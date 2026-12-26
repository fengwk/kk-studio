import { useEffect, useId, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { useI18n } from '@/shared/i18n'
import { Badge } from '@/shared/ui/data/Badge'
import { Mono } from '@/shared/ui/data/Mono'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import {
  environmentResourceQueryKeys,
  getLocalRuntimeInventory,
  listLocalRuntimes,
  type LocalRuntime,
  type RuntimeInventory,
  type RuntimeInventoryKind,
} from './local-resources'
import {
  environmentResourceErrorText,
  isAbsolutePath,
  RUNTIME_INVENTORY_KIND_LABEL_KEY,
  RUNTIME_INVENTORY_KINDS,
} from './environment-resource-utils'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import './environment-resources.css'

interface RuntimeRowProps {
  environment: EnvironmentDTO
  runtime: LocalRuntime
}

function RuntimeRow({ environment, runtime }: RuntimeRowProps) {
  const { t } = useI18n()
  const idPrefix = useId().replace(/[^a-zA-Z0-9_-]/g, '')
  const cwdId = `runtime-cwd-${idPrefix}`
  const cwdErrorId = `${cwdId}-error`
  const kindId = `runtime-kind-${idPrefix}`
  const [expanded, setExpanded] = useState(false)
  const [cwd, setCwd] = useState('')
  const [kind, setKind] = useState<RuntimeInventoryKind>('skills')
  const [cwdError, setCwdError] = useState<string | null>(null)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [result, setResult] = useState<RuntimeInventory | null>(null)
  const controllerRef = useRef<AbortController | null>(null)

  useEffect(() => () => controllerRef.current?.abort(), [])

  const kindOptions = RUNTIME_INVENTORY_KINDS.map((value) => ({
    value,
    label: t(RUNTIME_INVENTORY_KIND_LABEL_KEY[value]),
  }))

  async function runQuery() {
    const trimmedCwd = cwd.trim()
    if (!isAbsolutePath(trimmedCwd)) {
      setCwdError(t('ai.environment.runtimes.cwdInvalid'))
      return
    }
    setCwdError(null)
    setError(null)
    setResult(null)
    controllerRef.current?.abort()
    const controller = new AbortController()
    controllerRef.current = controller
    setPending(true)
    try {
      const inventory = await getLocalRuntimeInventory(
        environment.id,
        runtime.runtime,
        { cwd: trimmedCwd, kind },
        controller.signal,
      )
      if (controller.signal.aborted) return
      setResult(inventory)
    } catch (failure) {
      if (controller.signal.aborted) return
      setError(environmentResourceErrorText(
        failure,
        t,
        'ai.environment.runtimes.queryFailed',
      ))
    } finally {
      if (controllerRef.current === controller) {
        controllerRef.current = null
        setPending(false)
      }
    }
  }

  return (
    <li className="env-runtime-item">
      <div className="env-runtime-summary">
        <div className="env-runtime-main">
          <span className="env-runtime-name">{runtime.runtime}</span>
          {runtime.version
            ? <Mono className="env-runtime-version">{runtime.version}</Mono>
            : <span className="env-runtime-version">—</span>}
          {runtime.probeFailed ? (
            <Badge tone="warning">{t('ai.environment.runtimes.detectionFailed')}</Badge>
          ) : (
            <>
              <Badge tone={runtime.installed ? 'success' : 'neutral'}>
                {t(runtime.installed
                  ? 'ai.environment.runtimes.installed'
                  : 'ai.environment.runtimes.notInstalled')}
              </Badge>
              <Badge tone={runtime.supported ? 'success' : 'warning'}>
                {t(runtime.supported
                  ? 'ai.environment.runtimes.supported'
                  : 'ai.environment.runtimes.unsupported')}
              </Badge>
            </>
          )}
          {runtime.nativeAgent ? (
            <Badge tone="info">{t('ai.environment.runtimes.nativeAgent')}</Badge>
          ) : null}
        </div>
        <Button
          size="compact"
          variant="secondary"
          aria-expanded={expanded}
          aria-label={t(
            expanded
              ? 'ai.environment.runtimes.collapseLabel'
              : 'ai.environment.runtimes.detailsLabel',
            { runtime: runtime.runtime },
          )}
          onClick={() => setExpanded((current) => !current)}
        >
          {t('ai.environment.runtimes.details')}
        </Button>
      </div>
      {expanded ? (
        <div className="env-runtime-details">
          <div className="env-runtime-query-form">
            <div className={`form-group${cwdError ? ' is-error' : ''}`}>
              <FieldLabel htmlFor={cwdId}>{t('ai.environment.runtimes.cwd')}</FieldLabel>
              <TextInput
                id={cwdId}
                value={cwd}
                placeholder={t('ai.environment.runtimes.cwdPlaceholder')}
                invalid={cwdError != null}
                aria-describedby={cwdError ? cwdErrorId : undefined}
                disabled={pending}
                onChange={(event) => {
                  setCwd(event.target.value)
                  setCwdError(null)
                  setError(null)
                  setResult(null)
                }}
              />
            </div>
            <div className="form-group">
              <FieldLabel htmlFor={kindId}>{t('ai.environment.runtimes.kind')}</FieldLabel>
              <Select
                id={kindId}
                value={kind}
                options={kindOptions}
                disabled={pending}
                onChange={(next) => {
                  if (!RUNTIME_INVENTORY_KINDS.includes(next as RuntimeInventoryKind)) return
                  setKind(next as RuntimeInventoryKind)
                  setError(null)
                  setResult(null)
                }}
              />
            </div>
            <Button
              variant="secondary"
              className="env-runtime-query-button"
              loading={pending}
              onClick={() => void runQuery()}
            >
              {t('ai.environment.runtimes.query')}
            </Button>
          </div>
          {cwdError ? <FieldError id={cwdErrorId} role="alert">{cwdError}</FieldError> : null}
          {error ? <p className="env-resource-error" role="alert">{error}</p> : null}
          {result ? (
            <div className="env-runtime-inventory">
              <div className="env-runtime-inventory-header">
                {result.partial ? (
                  <Badge tone="warning">{t('ai.environment.runtimes.partial')}</Badge>
                ) : null}
              </div>
              {result.status === 'unsupported' ? (
                <p className="env-runtime-inventory-status" role="status">
                  {t('ai.environment.runtimes.status.unsupported')}
                </p>
              ) : result.status === 'unavailable' ? (
                <p className="env-runtime-inventory-status" role="status">
                  {t('ai.environment.runtimes.status.unavailable')}
                </p>
              ) : result.items.length === 0 ? (
                <StateBlock title={t('ai.environment.runtimes.emptyItems')} />
              ) : (
                <ul
                  className="env-runtime-inventory-items"
                  aria-label={t('ai.environment.runtimes.itemsLabel')}
                >
                  {result.items.map((item, index) => (
                    <li key={`${item.name}-${index}`} className="env-runtime-inventory-item">
                      <span className="env-runtime-inventory-name">{item.name}</span>
                      {item.description ? (
                        <span className="env-runtime-inventory-description">
                          {item.description}
                        </span>
                      ) : null}
                    </li>
                  ))}
                </ul>
              )}
            </div>
          ) : null}
        </div>
      ) : null}
    </li>
  )
}

export interface EnvironmentLocalRuntimesSectionProps {
  environment: EnvironmentDTO
}

/** 当前主机的原生运行时清单；详情只在用户显式点击后按指定绝对工作目录查询。 */
export function EnvironmentLocalRuntimesSection({
  environment,
}: EnvironmentLocalRuntimesSectionProps) {
  const { t } = useI18n()
  const offline = environment.status === 'OFFLINE'
  const runtimesQuery = useQuery({
    queryKey: environmentResourceQueryKeys.localRuntimes(environment.id),
    queryFn: ({ signal }) => listLocalRuntimes(environment.id, signal),
    enabled: !offline,
  })
  const runtimes = runtimesQuery.data ?? []

  return (
    <section className="env-mgmt-section" aria-label={t('ai.environment.runtimes.title')}>
      <div className="env-mgmt-section-header">
        <h3 className="env-mgmt-section-title">{t('ai.environment.runtimes.title')}</h3>
      </div>
      {offline ? (
        <StateBlock title={t('ai.environment.runtimes.offline')} />
      ) : runtimesQuery.isPending ? (
        <LoadingIndicator label={t('ai.environment.runtimes.loading')} />
      ) : runtimesQuery.isError ? (
        <div className="env-events-failure">
          <StateBlock tone="danger" title={t('ai.environment.runtimes.loadFailed')} />
          <Button
            size="compact"
            variant="secondary"
            disabled={runtimesQuery.isFetching}
            onClick={() => void runtimesQuery.refetch({ cancelRefetch: false })}
          >
            {t('shared.retry')}
          </Button>
        </div>
      ) : runtimes.length === 0 ? (
        <StateBlock title={t('ai.environment.runtimes.empty')} />
      ) : (
        <ul className="env-runtime-list" aria-label={t('ai.environment.runtimes.listLabel')}>
          {runtimes.map((runtime) => (
            <RuntimeRow
              key={runtime.runtime}
              environment={environment}
              runtime={runtime}
            />
          ))}
        </ul>
      )}
    </section>
  )
}
