import { useId, useState } from 'react'
import { AgentPermissionNote } from '@/features/catalog/AgentPermissionNote'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { joinDescribedBy, useFieldErrorId } from '@/shared/ui/controls/field-error'
import { Select } from '@/shared/ui/controls/Select'
import type { SelectOption } from '@/shared/lib/select-option'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { HelpHint } from '@/shared/ui/controls/HelpHint'
import { AgentSkillInput } from '@/features/catalog/AgentSkillInput'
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
import { useLocalRuntimeProbe } from '@/features/catalog/useLocalRuntimeProbe'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { ResourceFieldKey } from '@/features/catalog/draft-error'
import { useI18n } from '@/shared/i18n'
import type {
  AgentDTO,
  EnvironmentDTO,
  ModelDTO,
  SkillRepositoryDTO,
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
  skillRepositories = [],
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
  skillRepositories?: SkillRepositoryDTO[]
  capabilityDirectories?: Partial<Record<'tools' | 'subagents' | 'environments' | 'skills', CapabilityDirectory>>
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
  const environmentErrorId = useFieldErrorId(fieldErrors.environmentId)
  const skillsErrorId = useFieldErrorId(fieldErrors.skillIds)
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
  const environmentDirectory = capabilityDirectories?.environments
  const environmentStatus = environmentDirectory?.status ?? 'ready'
  const selectedEnvironment = environments.find((environment) => environment.id === draft.environmentId)
  const environmentOnline = selectedEnvironment?.status === 'READY'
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
      skillIds: clearSkills ? [] : draft.skillIds,
      useProjectSkills: !clearSkills && draft.useProjectSkills,
    })
  }

  function changeRuntime(next: string) {
    if (next === draft.runtime) {
      return
    }
    if (!runtimeSupportsSkills(next) && (draft.skillIds.length > 0 || draft.useProjectSkills)) {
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
    .filter((environment) => environment.status === 'READY')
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
  const selectedRuntimeProbe = runtimeProbeReady
    ? runtimeProbe.runtimes.find((item) => item.runtime === draft.runtime)
    : undefined
  const runtimeDetectionFailed = runtimeProbeReady
    && (selectedRuntimeProbe?.probeFailed === true
      || (installedRuntimeChoices.length === 0 && runtimeProbe.runtimes.some((item) => item.probeFailed)))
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
    const reason = selectedRuntimeProbe?.probeFailed ? t('ai.catalog.form.runtimeDetectionFailed') : t('ai.catalog.form.runtimeUnavailable')
    addRuntimeOption(
      draft.runtime,
      runtimeProbeReady ? `${draft.runtime} · ${reason}` : draft.runtime,
      true,
    )
  }
  const runtimeDisabled = draft.environmentId === ''
    || !runtimeProbeReady
    || installedRuntimeChoices.length === 0

  const skillsUnsupported = !isBuiltin && !runtimeSupportsSkills(draft.runtime)
  const skillsField = (
    <div className={`form-group${fieldErrors.skillIds ? ' is-error' : ''}`}>
      <FieldLabel htmlFor={skillsId}>{t('ai.catalog.form.agentSkills')}</FieldLabel>
      {skillsUnsupported ? <p className="inline-hint" role="status">{t('ai.catalog.form.skillsUnsupported')}</p> : null}
      <AgentSkillInput
        id={skillsId}
        value={draft.skillIds}
        onChange={(skillIds) => onChange({ ...draft, skillIds })}
        repositories={skillRepositories}
        directory={capabilityDirectories?.skills}
        disabled={skillsUnsupported}
        invalid={Boolean(fieldErrors.skillIds)}
        describedBy={skillsErrorId}
      />
      {fieldErrors.skillIds ? <FieldError id={skillsErrorId}>{fieldErrors.skillIds}</FieldError> : null}
      <div className="agent-checkbox-row">
        <Checkbox
          checked={draft.useProjectSkills}
          disabled={skillsUnsupported}
          label={t('ai.catalog.form.useProjectSkills')}
          onChange={(useProjectSkills) => onChange({ ...draft, useProjectSkills })}
        />
        <HelpHint label={t('shared.helpAbout', { topic: t('ai.catalog.form.useProjectSkills') })}>
          {t('ai.catalog.form.useProjectSkillsHint')}
        </HelpHint>
      </div>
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
        <div className="form-group">
          <div className="agent-checkbox-row">
            <Checkbox
              checked={draft.allowDelegation}
              label={t('ai.catalog.form.allowDelegation')}
              onChange={(allowDelegation) => onChange({ ...draft, allowDelegation })}
            />
            <HelpHint label={t('shared.helpAbout', { topic: t('ai.catalog.form.allowDelegation') })}>
              {t('ai.catalog.form.allowDelegationHint')}
            </HelpHint>
          </div>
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
              <div className="form-group">
                <FieldLabel htmlFor={variantId}>{t('ai.catalog.form.defaultVariantOverride')}</FieldLabel>
                <Select
                  id={variantId}
                  value={draft.variant}
                  disabled={variantOptions.length === 0}
                  options={[{ value: '', label: t('ai.catalog.form.useModelDefault') }, ...variantOptions]}
                  onChange={(variant) => onChange({ ...draft, variant })}
                />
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
            {runtimeProbeReady && runtimeDetectionFailed ? (
              <span className="inline-hint" role="status">{t('ai.catalog.form.runtimeDetectionFailed')}</span>
            ) : runtimeProbeReady && installedRuntimeChoices.length === 0 ? (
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
