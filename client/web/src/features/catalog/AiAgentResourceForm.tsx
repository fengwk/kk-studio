import { useId, useState } from 'react'
import { AgentPermissionNote } from '@/features/catalog/AgentPermissionNote'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { joinDescribedBy, useFieldErrorId } from '@/shared/ui/controls/field-error'
import { Select } from '@/shared/ui/controls/Select'
import type { SelectOption } from '@/shared/ui/controls/select-option'
import { SkillNameInput } from '@/shared/ui/controls/SkillNameInput'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import type { ConfirmModalState } from '@/shared/ui/overlays/confirm-modal'
import {
  agentCapabilityCandidates,
  isAgentModelUnavailable,
} from '@/features/catalog/agent-form-candidates'
import { CatalogEditorSection } from '@/features/catalog/CatalogEditorSection'
import {
  CapabilitySelectionPanel,
  type CapabilityDirectory,
} from '@/features/catalog/CapabilitySelectionPanels'
import {
  runtimeSupportsLaunchArgs,
  runtimeSupportsNativeAgent,
  runtimeSupportsSkills,
} from '@/features/catalog/agent-runtime-catalog'
import { useAgentSkillCandidates } from '@/features/catalog/useAgentSkillCandidates'
import { useLocalRuntimeProbe } from '@/features/catalog/useLocalRuntimeProbe'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { ResourceFieldKey } from '@/features/catalog/ai-resource-form-validation'
import { useI18n } from '@/shared/i18n'
import type {
  AgentDTO,
  EnvironmentDTO,
  ModelDTO,
  ToolCatalogEntryDTO,
} from '@/shared/api/generated/contracts'
import { variantOptionsFromModel } from '@/shared/lib/model-variant-options'
import './catalog-form-layout.css'
import './capability-picker.css'

function toggleValue(items: string[], value: string): string[] {
  return items.includes(value) ? items.filter((item) => item !== value) : [...items, value]
}

export function AgentForm({
  draft,
  parentId,
  mode = 'create',
  models,
  toolCatalog = [],
  agents = [],
  environments = [],
  capabilityDirectories,
  fieldErrors = {},
  onChange,
}: {
  draft: AgentDraft
  parentId?: string
  mode?: 'create' | 'edit'
  models: ModelDTO[]
  toolCatalog?: ToolCatalogEntryDTO[]
  agents?: AgentDTO[]
  environments?: EnvironmentDTO[]
  capabilityDirectories?: Partial<Record<'tools' | 'subagents' | 'environments', CapabilityDirectory>>
  fieldErrors?: Partial<Record<ResourceFieldKey, string>>
  onChange: (draft: AgentDraft) => void
}) {
  const { t } = useI18n()
  const nameId = useId()
  const descriptionId = useId()
  const driverId = useId()
  const skillsId = useId()
  const modelId = useId()
  const variantId = useId()
  const environmentIdFieldId = useId()
  const runtimeId = useId()
  const runtimeModelId = useId()
  const effortId = useId()
  const nativeAgentId = useId()
  const launchArgsId = useId()
  const [confirmation, setConfirmation] = useState<ConfirmModalState | null>(null)
  const isBuiltin = draft.driver === 'builtin'
  const nameErrorId = useFieldErrorId(fieldErrors.name)
  const modelErrorId = useFieldErrorId(fieldErrors.defaultModelId)
  const variantErrorId = useFieldErrorId(fieldErrors.variant)
  const environmentErrorId = useFieldErrorId(fieldErrors.environmentId)
  const skillsErrorId = useFieldErrorId(fieldErrors.skills)
  const runtimeErrorId = useFieldErrorId(fieldErrors.runtime)
  const variants = variantOptionsFromModel(models.find((model) => model.id === draft.defaultModelId))
  const variantOptions = variants.map((value) => ({ value, label: value }))
  if (draft.variant && !variants.includes(draft.variant)) {
    variantOptions.unshift({ value: draft.variant, label: `${draft.variant} · ${t('ai.catalog.form.unavailable')}` })
  }
  const modelOptions = models.map((model) => ({ value: model.id, label: model.name }))
  const modelUnavailable = isAgentModelUnavailable(draft, models, mode)
  const {
    tools: toolCandidates,
    selectedTools: visibleSelectedTools,
    subagents: subagentCandidates,
  } = agentCapabilityCandidates({ draft, mode, toolCatalog, agents, parentId })
  const skillCandidates = useAgentSkillCandidates(environments, isBuiltin ? undefined : draft.environmentId)
  const environmentDirectory = capabilityDirectories?.environments
  const environmentStatus = environmentDirectory?.status ?? 'ready'
  const selectedEnvironment = environments.find((environment) => environment.id === draft.environmentId)
  const environmentOnline = selectedEnvironment?.ready === true
  const runtimeProbe = useLocalRuntimeProbe(draft.environmentId, environmentOnline)

  const environmentLabel = (id: string) => environments.find((environment) => environment.id === id)?.name ?? id

  function requestConfirmation(options: Omit<ConfirmModalState, 'onConfirm'> & { onConfirm: () => void }) {
    setConfirmation({
      ...options,
      icon: 'refresh',
      onConfirm: () => {
        setConfirmation(null)
        options.onConfirm()
      },
    })
  }

  function changeDriver(driver: 'builtin' | 'local') {
    if (driver === 'builtin') {
      onChange({
        ...draft,
        driver,
        environmentId: '',
        runtime: '',
        model: '',
        effort: '',
        nativeAgent: '',
        launchArgs: [],
      })
    } else {
      onChange({
        ...draft,
        driver,
        defaultModelId: '',
        variant: '',
        systemPrompt: '',
        tools: [],
        subagentIds: [],
        environmentId: '',
        runtime: '',
        model: '',
        effort: '',
        nativeAgent: '',
        launchArgs: [],
      })
    }
  }

  function applyEnvironment(next: string) {
    onChange({
      ...draft,
      environmentId: next,
      runtime: '',
      model: '',
      effort: '',
      nativeAgent: '',
      launchArgs: [],
    })
  }

  function changeEnvironment(next: string) {
    if (next === draft.environmentId) {
      return
    }
    if (mode === 'edit' && draft.environmentId !== '') {
      requestConfirmation({
        title: t('ai.catalog.form.rebindTitle'),
        description: t('ai.catalog.form.rebindDescription', {
          name: draft.name.trim() || t('ai.catalog.resourceType.agent'),
          from: environmentLabel(draft.environmentId),
          to: environmentLabel(next),
        }),
        confirmLabel: t('ai.catalog.form.rebindConfirm'),
        onConfirm: () => applyEnvironment(next),
      })
      return
    }
    applyEnvironment(next)
  }

  function applyRuntime(next: string, clearSkills: boolean) {
    onChange({
      ...draft,
      runtime: next,
      model: '',
      effort: '',
      nativeAgent: '',
      launchArgs: [],
      skills: clearSkills ? [] : draft.skills,
    })
  }

  function changeRuntime(next: string) {
    if (next === draft.runtime) {
      return
    }
    if (!runtimeSupportsSkills(next) && draft.skills.length > 0) {
      requestConfirmation({
        title: t('ai.catalog.form.skillsClearTitle'),
        description: t('ai.catalog.form.skillsClearDescription', { runtime: next }),
        confirmLabel: t('ai.catalog.form.skillsClearConfirm'),
        onConfirm: () => applyRuntime(next, true),
      })
      return
    }
    applyRuntime(next, false)
  }

  const environmentOptions: SelectOption[] = environments
    .filter((environment) => environment.ready)
    .map((environment) => ({ value: environment.id, label: environment.name }))
  if (draft.environmentId && !environmentOptions.some((option) => option.value === draft.environmentId)) {
    const bound = environments.find((environment) => environment.id === draft.environmentId)
    environmentOptions.push({
      value: draft.environmentId,
      label: bound
        ? `${bound.name} · ${t('ai.catalog.form.environmentOffline')}`
        : `${t('ai.catalog.form.environmentUnavailable')} · ${draft.environmentId}`,
    })
  }

  const runtimeProbeReady = environmentOnline && runtimeProbe.status === 'ready'
  const installedRuntimeChoices = runtimeProbeReady
    ? runtimeProbe.runtimes.filter((runtime) => runtime.supported && runtime.installed)
    : []
  const runtimeOptions: SelectOption[] = []
  const runtimeOptionValues = new Set<string>()
  const addRuntimeOption = (value: string, label: string, disabled = false) => {
    if (value === '' || runtimeOptionValues.has(value)) {
      return
    }
    runtimeOptionValues.add(value)
    runtimeOptions.push({ value, label, disabled })
  }
  for (const runtime of installedRuntimeChoices) {
    const version = runtime.version.trim()
    addRuntimeOption(runtime.runtime, [runtime.runtime, version === '' ? null : version].filter(Boolean).join(' · '))
  }
  if (draft.environmentId !== '' && draft.runtime && !runtimeOptionValues.has(draft.runtime)) {
    addRuntimeOption(
      draft.runtime,
      runtimeProbeReady ? `${draft.runtime} · ${t('ai.catalog.form.runtimeUnavailable')}` : draft.runtime,
      true,
    )
  }
  const runtimeDisabled = draft.environmentId === ''
    || !runtimeProbeReady
    || installedRuntimeChoices.length === 0

  const skillsUnsupported = !isBuiltin && !runtimeSupportsSkills(draft.runtime)
  const skillsField = skillsUnsupported ? (
    <div className={`form-group${fieldErrors.skills ? ' is-error' : ''}`}>
      <FieldLabel>{t('ai.catalog.form.agentSkills')}</FieldLabel>
      <p className="inline-hint" role="status">{t('ai.catalog.form.skillsUnsupported')}</p>
      {fieldErrors.skills ? <FieldError id={skillsErrorId}>{fieldErrors.skills}</FieldError> : null}
    </div>
  ) : (
    <div className={`form-group${fieldErrors.skills ? ' is-error' : ''}`}>
      <FieldLabel htmlFor={skillsId}>{t('ai.catalog.form.agentSkills')}</FieldLabel>
      <SkillNameInput
        id={skillsId}
        label={t('ai.catalog.form.agentSkills')}
        value={draft.skills}
        onChange={(skills) => onChange({ ...draft, skills })}
        candidates={skillCandidates.snapshot.items}
        candidateStatus={{
          loading: skillCandidates.snapshot.loading,
          attempted: skillCandidates.snapshot.attempted,
          failed: skillCandidates.snapshot.failed,
          total: skillCandidates.snapshot.total,
        }}
        onCandidatesFocus={skillCandidates.refresh}
        onRetryCandidates={skillCandidates.refresh}
        invalid={Boolean(fieldErrors.skills)}
        describedBy={fieldErrors.skills ? skillsErrorId : undefined}
        placeholder={t('ai.catalog.form.skillsPlaceholder')}
      />
      {fieldErrors.skills ? <FieldError id={skillsErrorId}>{fieldErrors.skills}</FieldError> : null}
    </div>
  )

  return (
    <>
      <CatalogEditorSection name="basics">
        <div className="form-grid-2">
          <div className={`form-group${fieldErrors.name ? ' is-error' : ''}`}>
            <FieldLabel required htmlFor={nameId}>{t('ai.catalog.form.name')}</FieldLabel>
            <TextInput
              id={nameId}
              invalid={Boolean(fieldErrors.name)}
              aria-describedby={nameErrorId}
              value={draft.name}
              onChange={(event) => onChange({ ...draft, name: event.target.value })}
              placeholder="default-assistant"
              readOnly={mode === 'edit'}
              required
            />
            {fieldErrors.name ? <FieldError id={nameErrorId}>{fieldErrors.name}</FieldError> : null}
          </div>
          <div className="form-group">
            <FieldLabel required htmlFor={driverId}>{t('ai.catalog.form.agentDriver')}</FieldLabel>
            <Select
              id={driverId}
              value={draft.driver}
              options={[
                { value: 'builtin', label: t('ai.catalog.form.agentDriverBuiltin') },
                { value: 'local', label: t('ai.catalog.form.agentDriverLocal') },
              ]}
              onChange={(driver) => changeDriver(driver as 'builtin' | 'local')}
              required
            />
          </div>
        </div>
        <div className="form-group">
          <FieldLabel htmlFor={descriptionId}>{t('ai.catalog.form.description')}</FieldLabel>
          <TextArea
            id={descriptionId}
            value={draft.description}
            onChange={(event) => onChange({ ...draft, description: event.target.value })}
            placeholder={t('ai.catalog.form.descriptionPlaceholder')}
            rows={2}
          />
        </div>
      </CatalogEditorSection>

      {isBuiltin ? (
        <>
          <CatalogEditorSection name="execution">
            <div className="form-grid-2">
              <div className={`form-group${fieldErrors.defaultModelId ? ' is-error' : ''}`}>
                <FieldLabel htmlFor={modelId}>{t('ai.catalog.form.defaultModel')}</FieldLabel>
                <Select
                  id={modelId}
                  value={draft.defaultModelId}
                  options={[{ value: '', label: t('ai.catalog.form.noDefaultModel') }, ...modelOptions]}
                  placeholder={t('ai.catalog.form.defaultModel')}
                  onChange={(defaultModelId) => onChange({ ...draft, defaultModelId, variant: '' })}
                  aria-invalid={Boolean(fieldErrors.defaultModelId) || modelUnavailable}
                  aria-describedby={joinDescribedBy(modelUnavailable ? 'agent-model-identity-status' : undefined, modelErrorId)}
                />
                {modelUnavailable ? <span id="agent-model-identity-status" className="inline-hint" role="status">{t('ai.catalog.form.unavailableIdentityHint')}</span> : null}
                {fieldErrors.defaultModelId ? <FieldError id={modelErrorId}>{fieldErrors.defaultModelId}</FieldError> : null}
                {models.length === 0 ? <span className="inline-hint" role="status">{t('ai.catalog.form.needModel')}</span> : null}
              </div>
              <div className={`form-group${fieldErrors.variant ? ' is-error' : ''}`}>
                <FieldLabel htmlFor={variantId}>{t('ai.catalog.form.defaultVariantOverride')}</FieldLabel>
                <Select
                  id={variantId}
                  aria-invalid={Boolean(fieldErrors.variant)}
                  aria-describedby={variantErrorId}
                  value={draft.variant}
                  disabled={variantOptions.length === 0}
                  options={[{ value: '', label: t('ai.catalog.form.useModelDefault') }, ...variantOptions]}
                  onChange={(variant) => onChange({ ...draft, variant })}
                />
                {fieldErrors.variant ? <FieldError id={variantErrorId}>{fieldErrors.variant}</FieldError> : null}
              </div>
            </div>
          </CatalogEditorSection>
          <CatalogEditorSection name="prompt">
            <div className="form-group">
              <TextArea
                aria-label={t('ai.catalog.form.systemPrompt')}
                value={draft.systemPrompt}
                onChange={(event) => onChange({ ...draft, systemPrompt: event.target.value })}
                placeholder={t('ai.catalog.form.systemPromptPlaceholder')}
                rows={4}
              />
            </div>
          </CatalogEditorSection>
          <CatalogEditorSection name="capabilities">
            <CapabilitySelectionPanel
              label={t('ai.catalog.form.agentTools')}
              searchLabel={t('ai.catalog.form.searchTools')}
              options={toolCandidates}
              selected={visibleSelectedTools}
              emptyText={t('ai.catalog.form.noCandidateTools')}
              directory={capabilityDirectories?.tools}
              error={fieldErrors.tools}
              onToggle={(value) => onChange({ ...draft, tools: toggleValue(draft.tools, value) })}
            />
            {skillsField}
            <CapabilitySelectionPanel
              label={t('ai.catalog.form.agentSubagents')}
              searchLabel={t('ai.catalog.form.searchSubagents')}
              options={subagentCandidates}
              selected={draft.subagentIds}
              emptyText={t('ai.catalog.form.noCandidateSubagents')}
              directory={capabilityDirectories?.subagents}
              error={fieldErrors.subagentIds}
              onToggle={(value) => onChange({ ...draft, subagentIds: toggleValue(draft.subagentIds, value) })}
            />
          </CatalogEditorSection>
        </>
      ) : (
        <CatalogEditorSection name="execution">
          <div className={`form-group${fieldErrors.environmentId ? ' is-error' : ''}`}>
            <FieldLabel required htmlFor={environmentIdFieldId}>{t('ai.catalog.form.agentEnvironment')}</FieldLabel>
            <Select
              id={environmentIdFieldId}
              value={draft.environmentId}
              placeholder={t('ai.catalog.form.agentEnvironmentPlaceholder')}
              options={environmentOptions}
              disabled={environmentStatus === 'loading' && environmentOptions.length === 0}
              onChange={changeEnvironment}
              aria-invalid={Boolean(fieldErrors.environmentId)}
              aria-describedby={environmentErrorId}
              required
            />
            {environmentStatus === 'loading' ? (
              <span className="inline-hint" role="status">{t('ai.common.loadingResources')}</span>
            ) : null}
            {environmentStatus === 'error' ? (
              <div className="inline-hint" role="alert">
                {t('ai.catalog.form.environmentLoadFailed')}{' '}
                <button type="button" className="ui-tag-candidate-retry" onClick={environmentDirectory?.retry}>{t('shared.retry')}</button>
              </div>
            ) : null}
            {environmentStatus === 'ready' && environmentOptions.length === 0 ? (
              <span className="inline-hint" role="status">{t('ai.catalog.form.noOnlineEnvironments')}</span>
            ) : null}
            {fieldErrors.environmentId ? <FieldError id={environmentErrorId}>{fieldErrors.environmentId}</FieldError> : null}
          </div>
          <div className={`form-group${fieldErrors.runtime ? ' is-error' : ''}`}>
            <FieldLabel required htmlFor={runtimeId}>{t('ai.catalog.form.agentRuntime')}</FieldLabel>
            <Select
              id={runtimeId}
              value={draft.runtime}
              placeholder={draft.environmentId === '' ? t('ai.catalog.form.runtimeSelectEnvironment') : t('ai.catalog.form.agentRuntime')}
              options={runtimeOptions}
              disabled={runtimeDisabled}
              onChange={changeRuntime}
              aria-invalid={Boolean(fieldErrors.runtime)}
              aria-describedby={runtimeErrorId}
              required
            />
            {environmentOnline && runtimeProbe.status === 'loading' ? (
              <span className="inline-hint" role="status">{t('ai.common.loadingResources')}</span>
            ) : null}
            {environmentOnline && runtimeProbe.status === 'error' ? (
              <div className="inline-hint" role="alert">
                {t('ai.catalog.form.runtimeLoadFailed')}{' '}
                <button type="button" className="ui-tag-candidate-retry" onClick={runtimeProbe.retry}>{t('shared.retry')}</button>
              </div>
            ) : null}
            {runtimeProbeReady && installedRuntimeChoices.length === 0 ? (
              <span className="inline-hint" role="status">{t('ai.catalog.form.noInstalledRuntimes')}</span>
            ) : null}
            <AgentPermissionNote args={draft.launchArgs} probed={runtimeProbe.runtimes.find(item => item.runtime === draft.runtime)?.permissionMode} />
            {fieldErrors.runtime ? <FieldError id={runtimeErrorId}>{fieldErrors.runtime}</FieldError> : null}
          </div>
          <div className="form-group">
            <FieldLabel htmlFor={runtimeModelId}>{t('ai.catalog.form.agentModel')}</FieldLabel>
            <TextInput id={runtimeModelId} value={draft.model} onChange={(event) => onChange({ ...draft, model: event.target.value })} />
          </div>
          <div className="form-group">
            <FieldLabel htmlFor={effortId}>{t('ai.catalog.form.agentEffort')}</FieldLabel>
            <TextInput id={effortId} value={draft.effort} onChange={(event) => onChange({ ...draft, effort: event.target.value })} />
          </div>
          {runtimeSupportsNativeAgent(draft.runtime) ? (
            <div className="form-group">
              <FieldLabel htmlFor={nativeAgentId}>{t('ai.catalog.form.agentNativeAgent')}</FieldLabel>
              <TextInput id={nativeAgentId} value={draft.nativeAgent} onChange={(event) => onChange({ ...draft, nativeAgent: event.target.value })} />
            </div>
          ) : null}
          {draft.runtime !== '' && runtimeSupportsLaunchArgs(draft.runtime) ? (
            <div className="form-group">
              <FieldLabel htmlFor={launchArgsId} help={t('ai.catalog.form.agentLaunchArgsHint')}>{t('ai.catalog.form.agentLaunchArgs')}</FieldLabel>
              <TextArea
                id={launchArgsId}
                value={draft.launchArgs.join('\n')}
                onChange={(event) => onChange({ ...draft, launchArgs: event.target.value === '' ? [] : event.target.value.split('\n') })}
                rows={3}
              />
            </div>
          ) : null}
          {skillsField}
        </CatalogEditorSection>
      )}
      <ConfirmActionModal modal={confirmation} pending={false} onClose={() => setConfirmation(null)} />
    </>
  )
}
