import { useEffect, useId, useRef, useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { environmentService } from '@/features/environment/environment-service'
import {
  DEFAULT_BUILTIN_AGENTS_MD_PATH,
  EnvironmentConfigValidationError,
  builtinAgentsMdPathIssue,
  changesExistingMcpServer,
  mcpSecretPatch,
  validateDaemonConfig,
  validateEnvironmentName,
  validateEnvironmentNote,
} from '@/features/environment/environment-config-codec'
import { isConflictError } from '@/shared/api/client'
import { presentConflict, type ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { NumberInput } from '@/shared/ui/controls/NumberInput'
import { EnvironmentTextField } from './EnvironmentTextField'
import { StringTagInput } from '@/shared/ui/controls/StringTagInput'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { EnvironmentServerFields } from './EnvironmentServerFields'
import { serverConfig, serverDrafts } from './environment-server-drafts'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useI18n, type InterpolationValues, type TranslationKey } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import {
  environmentCapabilityLabel,
  environmentCapabilityNameLabel,
} from '@/shared/i18n/catalogs/environmentCapabilities'
import type {
  EnvironmentDTO,
  EnvironmentUpdateDTO,
} from '@/shared/api/generated/contracts'
import './environment-config.css'

type Translate = (key: TranslationKey, values?: InterpolationValues) => string

function isLspEnvError(field: string, lspServerNames: readonly string[]): boolean {
  if (lspServerNames.some((serverName) => field === `daemonConfig.lsp.servers.${serverName}`)) {
    return false
  }
  return lspServerNames.some((serverName) =>
    field === `daemonConfig.lsp.servers.${serverName}.env`
    || field.startsWith(`daemonConfig.lsp.servers.${serverName}.env.`),
  )
}

/** 只展示字段级提示，不把内部路径或异常原文当作产品文案。 */
function fieldMessage(t: Translate, field: string, lspServerNames: readonly string[]): string {
  if (field === 'name') return t('ai.environment.form.invalidName')
  if (field === 'note') return t('ai.environment.form.invalidNote')
  if (field === 'daemonConfig') return t('ai.environment.form.invalidConfig')
  if (field === 'daemonConfig.bashExecutable') return t('ai.environment.form.invalidBash')
  if (field === 'daemonConfig.proxyUrl') return t('ai.environment.form.invalidProxy')
  if (field.startsWith('daemonConfig.mcpServers')) {
    if (/^daemonConfig\.mcpServers\..+\.url$/.test(field)) return t('ai.environment.mcp.invalidUrl')
    return t('ai.environment.mcp.invalidServers')
  }
  if (isAgentsPathsError(field)) return t('ai.environment.form.invalidAgentsPath')
  if (field === 'daemonConfig.localAgent') return t('ai.environment.form.invalidConcurrency')
  if (field.startsWith('mcpSecretPatch')) return t('ai.environment.mcp.invalidSecrets')
  if (field.startsWith('daemonConfig.lsp')) {
    if (isLspEnvError(field, lspServerNames)) return t('ai.environment.lsp.invalidEnv')
    return t('ai.environment.form.invalidLsp')
  }
  return t('ai.environment.form.invalidField', { field })
}

const isAgentsPathsError = (field: string | null) => field === 'daemonConfig.builtinAgentsMdPaths'
  || !!field?.startsWith('daemonConfig.builtinAgentsMdPaths[')

const optionalText = (value: string): string | null => (value.trim() ? value : null)

export interface EnvironmentConfigModalProps {
  /** 缺省为创建；提供时编辑该卡片，name 不可改。 */
  environment?: EnvironmentDTO
  onClose: () => void
  /** 创建成功后可继续生成安装命令；编辑成功直接关闭。 */
  onCreated?: (environment: EnvironmentDTO) => void
}

/**
 * 创建与编辑共用一张完整卡片表单：name 仅创建可编辑，其余属性整体替换。
 * 配置校验与后端 DaemonConfigCodec 对齐；保存成功只代表 Studio 已接受配置，
 * 是否在目标 Daemon 生效由卡片配置状态继续呈现。
 */
export function EnvironmentConfigModal({
  environment,
  onClose,
  onCreated,
}: EnvironmentConfigModalProps) {
  const { t, locale } = useI18n()
  const queryClient = useQueryClient()
  const id = useId().replace(/[^a-zA-Z0-9_-]/g, '')
  const editing = environment != null
  const [name, setName] = useState(environment?.name ?? '')
  const [note, setNote] = useState(environment?.note ?? '')
  const [relayOnly, setRelayOnly] = useState(environment?.relayOnly ?? false)
  const [bashExecutable, setBashExecutable] = useState(
    environment?.daemonConfig.bashExecutable ?? '',
  )
  const [proxyUrl, setProxyUrl] = useState(environment?.daemonConfig.proxyUrl ?? '')
  const [servers, setServers] = useState(() => serverDrafts(environment?.daemonConfig))
  const [builtinAgentsMdPaths, setBuiltinAgentsMdPaths] = useState(
    () => environment?.daemonConfig.builtinAgentsMdPaths ?? [DEFAULT_BUILTIN_AGENTS_MD_PATH],
  )
  const agentsPathsLabel = t('ai.environment.form.agentsPaths')
  const [concurrency, setConcurrency] = useState(environment?.daemonConfig.localAgent?.maxConcurrentSessions.toString() ?? '')
  const [baseline, setBaseline] = useState(environment)
  const [confirmMcpChange, setConfirmMcpChange] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [failure, setFailure] = useState<{ field: string } | null>(null)
  const errorField = failure?.field ?? null
  const formRef = useRef<HTMLFormElement>(null)
  useEffect(() => {
    if (!failure) return
    const target = formRef.current?.querySelector<HTMLElement>('[aria-invalid="true"]:not([readonly])')
      ?? formRef.current?.querySelector<HTMLElement>('[data-environment-form-error]')
    target?.focus({ preventScroll: true })
    target?.scrollIntoView?.({ block: 'nearest' })
    const description = target?.getAttribute('aria-describedby')
    if (description) document.getElementById(description)?.scrollIntoView?.({ block: 'nearest' })
  }, [failure])
  const lspServerNames = servers.lsp.map((server) => server.name)
  const message = errorField ? fieldMessage(t, errorField, lspServerNames) : undefined
  const messageFor = (field: string) => errorField === field ? message : undefined
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)
  const configurationProblemNotices = (capability: string) => environment?.configurationProblems
    .filter((problem) => problem.capability === capability)
    .map((problem, index) => (
      <p className="environment-configuration-problem" role="status" key={`${problem.version}-${problem.field ?? ''}-${index}`}>
        <strong>{environmentCapabilityNameLabel(problem.capability, locale)}</strong>
        <code>{problem.field ?? environmentCapabilityLabel('environment.configurationProblem.unknownField', locale)}</code>
        <span>{environmentCapabilityLabel('environment.configurationProblem.retained', locale)}</span>
      </p>
    ))

  function readDaemonConfig() {
    const { lsp, mcpServers, secretRows } = serverConfig(servers, baseline?.daemonConfig)
    const daemonConfig = validateDaemonConfig({
      bashExecutable: optionalText(bashExecutable),
      lsp,
      proxyUrl: proxyUrl.trim() ? proxyUrl.trim() : null,
      builtinAgentsMdPaths,
      localAgent: concurrency.trim() ? { maxConcurrentSessions: Number(concurrency) } : baseline?.daemonConfig.localAgent != null ? null : undefined,
      mcpServers,
    })
    const patch = mcpSecretPatch(secretRows, daemonConfig.mcpServers)
    return { daemonConfig, patch, secretRows }
  }

  const saveMutation = useMutation({
    mutationFn: async () => {
      const canonicalName = baseline ? null : validateEnvironmentName(name.trim())
      const canonicalNote = validateEnvironmentNote(note)
      const { daemonConfig, patch } = readDaemonConfig()
      const data = { note: canonicalNote, daemonConfig, ...(patch && { mcpSecretPatch: patch }) }
      if (baseline) {
        const update: EnvironmentUpdateDTO = {
          ...data,
          expectedVersion: baseline.version,
          relayOnly,
        }
        return environmentService.updateEnvironment(baseline.id, update)
      }
      return environmentService.createEnvironment({ ...data, name: canonicalName! })
    },
    onSuccess: (card) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.environments.all })
      if (environment) {
        onClose()
      } else {
        onCreated?.(card)
      }
    },
    onError: (err: unknown) => {
      if (err instanceof EnvironmentConfigValidationError) {
        setFailure({ field: err.field })
        return
      }
      if (environment && isConflictError(err)) {
        setConflict(presentConflict(err))
        return
      }
      setFailure(null)
      setError(err instanceof Error ? err.message : String(err))
    },
  })

  /** 刷新比较基线，不替换用户草稿。 */
  async function refreshVersion() {
    if (!environment) return
    try {
      const fresh = await environmentService.getEnvironment(environment.id)
      setBaseline(fresh)
      setConflict(null)
    } catch (err) {
      setConflict(null)
      setError(err instanceof Error ? err.message : String(err))
    }
  }

  function submit(event: React.FormEvent) {
    event.preventDefault()
    if (saveMutation.isPending) return
    setError(null)
    setFailure(null)
    if (baseline) {
      try {
        validateEnvironmentNote(note)
        const { daemonConfig: { mcpServers: next }, secretRows } = readDaemonConfig()
        if (secretRows.some((row) => row.clear) || changesExistingMcpServer(baseline.daemonConfig.mcpServers, next)) {
          setConfirmMcpChange(true)
          return
        }
      } catch (err) {
        if (!(err instanceof EnvironmentConfigValidationError)) throw err
        setFailure({ field: err.field })
        return
      }
    }
    saveMutation.mutate()
  }

  return (
    <Dialog
      className="modal-touch-target environment-config-modal"
      title={
        environment
          ? t('ai.environment.form.editTitle', { name: environment.name })
          : t('ai.environment.create')
      }
      pending={saveMutation.isPending}
      onClose={onClose}
    >
      <form ref={formRef} className="modal-card-form" onSubmit={submit} onChange={() => setFailure(null)} noValidate>
        <div className="modal-body env-config-body">
          {errorField === 'daemonConfig' && <div data-environment-form-error tabIndex={-1}><FieldError role="alert">{message}</FieldError></div>}
          {environment ? (
            <div className="form-group">
              <label className="field-label" htmlFor={`${id}-name`}>
                {t('ai.environment.name')}
              </label>
              <TextInput id={`${id}-name`} value={environment.name} readOnly disabled />
              <p className="field-help">{t('ai.environment.form.nameImmutable')}</p>
            </div>
          ) : (
            <EnvironmentTextField label={t('ai.environment.name')} value={name} onChange={(e) => setName(e.target.value)}
              placeholder={t('ai.environment.namePlaceholder')} maxLength={64} required autoFocus error={messageFor('name')} />
          )}

          {environment ? (
            <div className="form-group">
              <Checkbox
                checked={relayOnly}
                onChange={setRelayOnly}
                label={t('relay.environment.relayOnly')}
                aria-describedby={`${id}-relay-only-help`}
              />
              <p id={`${id}-relay-only-help`} className="field-help">
                {t('relay.environment.relayOnly.hint')}
              </p>
            </div>
          ) : null}

          <EnvironmentTextField label={t('ai.environment.form.note')} value={note} onChange={(e) => setNote(e.target.value)}
            placeholder={t('ai.environment.form.notePlaceholder')} maxLength={512} error={messageFor('note')} />
          <EnvironmentTextField label={t('ai.environment.form.bashExecutable')} help={t('ai.environment.form.bashHelp')}
            value={bashExecutable} onChange={(e) => setBashExecutable(e.target.value)} placeholder="/bin/bash"
            error={messageFor('daemonConfig.bashExecutable')} />

          <EnvironmentServerFields section="lsp" drafts={servers} onChange={(drafts) => { setServers(drafts); setFailure(null) }} errorField={errorField} errorMessage={message}>
            {configurationProblemNotices('lsp')}
          </EnvironmentServerFields>

          <EnvironmentTextField label={t('ai.environment.form.proxyUrl')} help={t('ai.environment.form.proxyHelp')}
            value={proxyUrl} onChange={(e) => setProxyUrl(e.target.value)} placeholder={t('ai.environment.form.proxyPlaceholder')}
            error={messageFor('daemonConfig.proxyUrl')} />

          <div className="form-group">
            <FieldLabel htmlFor={`${id}-agents-paths`} help={t('ai.environment.form.agentsPathsHelp')}>{agentsPathsLabel}</FieldLabel>
            <StringTagInput id={`${id}-agents-paths`} label={agentsPathsLabel} value={builtinAgentsMdPaths}
              onChange={(paths) => { setBuiltinAgentsMdPaths(paths); setFailure(null) }}
              error={isAgentsPathsError(errorField) ? message : undefined} validateEntry={(entry, previous) => {
                const issue = builtinAgentsMdPathIssue(entry, previous)
                return issue ? t(`ai.environment.form.agentsPathError.${issue}`, { entry: entry.length > 100 ? `${entry.slice(0, 100)}…` : entry }) : undefined
              }} />
          </div>
          <div className="form-group">
            <FieldLabel htmlFor={`${id}-concurrency`} help={t('ai.environment.form.localConcurrencyHelp')}>
              {t('ai.environment.form.localConcurrency')}
            </FieldLabel>
            <NumberInput
              id={`${id}-concurrency`}
              min={1}
              max={128}
              step={1}
              value={concurrency}
              placeholder="4"
              invalid={Boolean(messageFor('daemonConfig.localAgent'))}
              aria-describedby={messageFor('daemonConfig.localAgent') ? `${id}-concurrency-error` : undefined}
              onChange={(next) => { setConcurrency(next); setFailure(null) }}
            />
            {messageFor('daemonConfig.localAgent') && (
              <FieldError id={`${id}-concurrency-error`} role="alert">{messageFor('daemonConfig.localAgent')}</FieldError>
            )}
          </div>
          {configurationProblemNotices('local-agent')}
          {errorField === 'daemonConfig.mcpServers' && <div data-environment-form-error tabIndex={-1}><FieldError role="alert">{message}</FieldError></div>}
          <EnvironmentServerFields section="mcp" drafts={servers} onChange={(drafts) => { setServers(drafts); setFailure(null) }} errorField={errorField} errorMessage={message}>
            {configurationProblemNotices('mcp')}
          </EnvironmentServerFields>

          {error ? (
            <p className="field-error" role="alert">
              {error}
            </p>
          ) : null}
        </div>
        <div className="modal-footer">
          <Button variant="secondary" onClick={onClose} disabled={saveMutation.isPending}>
            {t('shared.cancel')}
          </Button>
          <Button type="submit" loading={saveMutation.isPending}>
            {editing ? t('ai.environment.form.save') : t('ai.environment.form.create')}
          </Button>
        </div>
      </form>
      <ConfirmActionModal
        modal={confirmMcpChange ? {
          title: t('ai.environment.mcp.confirmTitle'),
          description: t('ai.environment.mcp.confirmDescription'),
          confirmLabel: t('ai.environment.form.save'),
          tone: 'danger',
          onConfirm: () => {
            setConfirmMcpChange(false)
            saveMutation.mutate()
          },
        } : null}
        className="modal-touch-target"
        pending={saveMutation.isPending}
        onClose={() => setConfirmMcpChange(false)}
      />
      <ConflictPresenter
        className="modal-touch-target"
        conflict={conflict}
        onClose={() => setConflict(null)}
        onRefresh={() => {
          void refreshVersion()
        }}
      />
    </Dialog>
  )
}
