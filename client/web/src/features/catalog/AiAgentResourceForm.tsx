import { useId } from 'react'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { joinDescribedBy, useFieldErrorId } from '@/shared/ui/controls/field-error'
import { Select } from '@/shared/ui/controls/Select'
import {
  agentCapabilityCandidates,
  isAgentModelUnavailable,
} from '@/features/catalog/agent-form-candidates'
import { CatalogEditorSection } from '@/features/catalog/CatalogEditorSection'
import {
  CapabilitySelectionPanel,
  type CapabilityDirectory,
} from '@/features/catalog/CapabilitySelectionPanels'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { ResourceFieldKey } from '@/features/catalog/ai-resource-form-validation'
import { useI18n } from '@/shared/i18n'
import type { AgentDTO, ModelDTO, ToolCatalogEntryDTO } from '@/shared/api/generated/contracts'
import { LOCAL_RUNTIMES } from '@/features/catalog/ai-agent-draft-codec'
import { variantOptionsFromModel } from '@/shared/lib/model-variant-options'
import './catalog-form-layout.css'
import './capability-picker.css'

function toggleValue(items: string[], value: string): string[] {
  return items.includes(value) ? items.filter((item) => item !== value) : [...items, value]
}

export function AgentForm({
  draft,
  mode = 'create',
  models,
  toolCatalog = [],
  agents = [],
  capabilityDirectories,
  fieldErrors = {},
  onChange,
}: {
  draft: AgentDraft
  mode?: 'create' | 'edit'
  models: ModelDTO[]
  toolCatalog?: ToolCatalogEntryDTO[]
  agents?: AgentDTO[]
  capabilityDirectories?: Partial<Record<'tools' | 'subagents', CapabilityDirectory>>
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
  const runtimeId = useId()
  const runtimeModelId = useId()
  const effortId = useId()
  const nativeAgentId = useId()
  const launchArgsId = useId()
  const isBuiltin = draft.driver === 'builtin'
  const nameErrorId = useFieldErrorId(fieldErrors.name)
  const modelErrorId = useFieldErrorId(fieldErrors.defaultModelId)
  const variantErrorId = useFieldErrorId(fieldErrors.variant)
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
  } = agentCapabilityCandidates({ draft, mode, toolCatalog, agents })

  function changeDriver(driver: 'builtin' | 'local') {
    if (driver === 'builtin') {
      onChange({
        ...draft,
        driver,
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
        skills: [],
        subagentIds: [],
      })
    }
  }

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
            <div className={`form-group${fieldErrors.skills ? ' is-error' : ''}`}>
              <FieldLabel htmlFor={skillsId}>{t('ai.catalog.form.agentSkills')}</FieldLabel>
              <TextArea
                id={skillsId}
                invalid={Boolean(fieldErrors.skills)}
                aria-describedby={joinDescribedBy(skillsId + '-hint', skillsErrorId)}
                value={draft.skills.join('\n')}
                onChange={(event) => onChange({ ...draft, skills: event.target.value === '' ? [] : event.target.value.split('\n') })}
                rows={3}
              />
              <p className="inline-hint" id={skillsId + '-hint'}>{t('ai.catalog.form.skillNamesHint')}</p>
              {fieldErrors.skills ? <FieldError id={skillsErrorId}>{fieldErrors.skills}</FieldError> : null}
            </div>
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
          <div className="form-group">
            <FieldLabel required htmlFor={runtimeId}>{t('ai.catalog.form.agentRuntime')}</FieldLabel>
            <Select
              id={runtimeId}
              value={draft.runtime}
              placeholder={t('ai.catalog.form.agentRuntime')}
              options={LOCAL_RUNTIMES.map((runtime) => ({ value: runtime, label: runtime }))}
              onChange={(runtime) => onChange({
                ...draft,
                runtime,
                nativeAgent: runtime === 'claude' ? draft.nativeAgent : '',
                launchArgs: runtime === 'pi' ? [] : draft.launchArgs,
              })}
              aria-invalid={Boolean(fieldErrors.runtime)}
              aria-describedby={runtimeErrorId}
              required
            />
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
          {draft.runtime === 'claude' ? (
            <div className="form-group">
              <FieldLabel htmlFor={nativeAgentId}>{t('ai.catalog.form.agentNativeAgent')}</FieldLabel>
              <TextInput id={nativeAgentId} value={draft.nativeAgent} onChange={(event) => onChange({ ...draft, nativeAgent: event.target.value })} />
            </div>
          ) : null}
          {draft.runtime !== 'pi' ? (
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
        </CatalogEditorSection>
      )}
    </>
  )
}
