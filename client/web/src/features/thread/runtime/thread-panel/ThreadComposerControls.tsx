import { useEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react'
import { formatModelLabel } from '@/features/catalog'
import type { HarnessLocalModelsDTO } from '@/shared/api/generated/contracts'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Button } from '@/shared/ui/controls/Button'
import { ComposerControlMenuPanel } from '@/features/thread/runtime/thread-panel/ComposerControlMenuPanel'
import { ComposerControlSettingsButtons } from '@/features/thread/runtime/thread-panel/ComposerControlSettingsButtons'
import {
  useDismissOnPointerDownOutside,
  useMenuOpenEffect,
} from '@/features/thread/runtime/thread-panel/useComposerControlMenuLifecycle'
import type {
  ThreadComposerControlMenu,
  ThreadComposerSettingsInput,
  ThreadLocalModelCatalog,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'
import {
  menuItems,
  usableModels,
  variantIds,
  type SelectableItem,
} from '@/features/thread/runtime/thread-panel/composer-control-menus'
import './thread-composer-controls.css'

const AGENT_DEFAULT_ITEM_ID = '__agent_default__'

/**
 * Composer 底栏的轻量 anchored menus。
 *
 * Agent 菜单来自当前可选项；Model 菜单直接使用账号内唯一的逻辑名。单 Model 存在多个
 * Variant 时进入第二级列表；组选择即完成，不提供组级 Variant 或伪造默认值。
 *
 * 本组件负责菜单的开合与选择分派；条目计算在 composer-control-menus.ts，listbox 的
 * 渲染在 ComposerControlMenuPanel 里。
 */
type ThreadComposerControlsProps = {
  settings: ThreadComposerSettingsInput
  menu: ThreadComposerControlMenu
  disabled: boolean
  onMenuChange: (menu: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => void
}

export function ThreadComposerControls({
  settings,
  menu,
  disabled,
  onMenuChange,
}: ThreadComposerControlsProps) {
  const { t } = useI18n()
  const hostRef = useRef<HTMLDivElement>(null)
  const listRef = useRef<HTMLUListElement>(null)
  const searchRef = useRef<HTMLInputElement>(null)
  const [activeId, setActiveId] = useState('')
  const [query, setQuery] = useState('')
  const [variantModelId, setVariantModelId] = useState<string | null>(null)
  const [localEffortModelId, setLocalEffortModelId] = useState<string | null>(null)
  const [previousMenu, setPreviousMenu] = useState<ThreadComposerControlMenu>(menu)
  // 渲染期复位：切换菜单的首帧就不带上一个菜单的查询与二级目标。
  if (menu !== previousMenu) {
    setPreviousMenu(menu)
    if (menu == null || menu === 'agent' || (menu === 'model' && previousMenu === 'agent')) {
      setQuery('')
    }
    if (menu == null || menu === 'agent') {
      setVariantModelId(null)
    }
    if (menu !== 'variant') {
      setLocalEffortModelId(null)
    }
  }

  const models = settings.models
  const agent = settings.agent
  const modelSelection = settings.modelSelection
  const localModel = settings.localModel
  const selectableModels = useMemo(() => usableModels(models), [models])
  const currentModel = models.find((model) => modelSelection?.modelId
    ? model.id === modelSelection.modelId
    : model.name === modelSelection?.modelName)
  const hasLocalModel = localModel != null
  const hasAgentDefault = settings.onUseAgentDefault != null
  const localData = localModel?.catalog.data
  // 二级菜单只保留目标 ID；刷新后目标消失不能改选当前生效模型。
  const variantTarget = hasLocalModel || localEffortModelId != null ? null
    : variantModelId == null ? currentModel ?? null
      : selectableModels.find(model => model.id === variantModelId) ?? null
  const localEffortTarget = localData?.kind === 'OK'
    ? localData.models.find(model => model.id === localEffortModelId && model.disabledReason == null)
    : undefined
  const browsing = menu === 'model' || menu === 'variant'
  const onBrowseChange = localModel?.onBrowseChange
  useEffect(() => {
    onBrowseChange?.(browsing)
  }, [browsing, onBrowseChange])
  const items = useMemo<SelectableItem[]>(() => {
    const agentDefault: SelectableItem[] = menu === 'model' && hasAgentDefault
      ? [{ id: AGENT_DEFAULT_ITEM_ID, label: t('ai.runtime.composer.agentDefault') }]
      : []
    if (hasLocalModel && menu === 'model') {
      return [...agentDefault, ...localModelItems(localData, t)]
    }
    if (hasLocalModel && menu === 'variant' && localEffortTarget != null) {
      return localEffortItems(localEffortTarget, t)
    }
    return [
      ...agentDefault,
      ...menuItems({
        menu,
        models: selectableModels,
        query,
        variantTarget,
        agents: agent?.options ?? [],
      }),
    ]
  }, [agent?.options, hasAgentDefault, hasLocalModel, localData, localEffortTarget, menu, query, selectableModels, t, variantTarget])

  let localEffortActiveId: string | undefined
  if (menu === 'variant' && localModel != null && localEffortTarget != null) {
    const effort = localModel.selection?.model === localEffortTarget.id
      ? localModel.selection.effort ?? localEffortTarget.defaultEffort
      : localEffortTarget.defaultEffort
    const selected = items.find((item) => localModelChoice(item.id)?.effort === (effort ?? null))
    localEffortActiveId = selected?.id ?? items[0]?.id ?? ''
  }
  useMenuOpenEffect({
    menu,
    settings,
    currentModel,
    variantTarget,
    modelSelection,
    localEffortActiveId,
    listRef,
    searchRef,
    setActiveId,
  })

  useDismissOnPointerDownOutside(hostRef, menu, onMenuChange)

  // 查询过滤后游标可能落在不存在的行：回到第一项，避免 Enter 命中隐藏项。
  useEffect(() => {
    // Local 目录读到之前保留当前选择的游标，避免回退到“Agent 默认”后被 Enter 误选。
    if (menu == null || (menu === 'model' && hasLocalModel && localData == null)) {
      return
    }
    setActiveId((current) => {
      if (items.some((item) => item.id === current && !item.disabled)) {
        return current
      }
      return items.find((item) => !item.disabled)?.id ?? ''
    })
  }, [hasLocalModel, items, localData, menu])

  useEffect(() => {
    const active = listRef.current?.querySelector<HTMLElement>('[aria-selected="true"]')
    active?.scrollIntoView({ block: 'nearest' })
  }, [activeId])

  function select(id: string) {
    if (disabled || items.find((item) => item.id === id)?.disabled
      || (menu === 'agent' && agent?.disabled)) {
      return
    }
    if (menu === 'model' && id === AGENT_DEFAULT_ITEM_ID) {
      settings.onUseAgentDefault?.()
      onMenuChange(null, true)
      return
    }
    if (localModel != null && menu === 'model') {
      const selected = localData?.kind === 'OK' ? localData.models.find((model) => model.id === id) : undefined
      if (selected == null || selected.disabledReason != null) {
        return
      }
      const effortLevels = localEffortLevels(selected)
      if (effortLevels.length > 1) {
        setLocalEffortModelId(selected.id)
        onMenuChange('variant')
      } else {
        localModel.onChange(selected.id, effortLevels[0] ?? null)
        onMenuChange(null, true)
      }
      return
    }
    if (localModel != null && menu === 'variant' && localEffortTarget != null) {
      const selected = localModelChoice(id)
      if (selected != null && selected.model === localEffortTarget.id
        && localEffortLevels(localEffortTarget).includes(selected.effort ?? '')) {
        localModel.onChange(selected.model, selected.effort)
        onMenuChange(null, true)
      }
      return
    }
    if (menu === 'agent') {
      if (!agent?.options.some((option) => option.value === id)) {
        return
      }
      agent.onChange(id)
      onMenuChange(null, true)
      return
    }
    if (menu === 'model') {
      const selected = models.find((model) => model.id === id)
      if (selected == null) {
        return
      }
      if (selected.type === 'GROUP') {
        // 组选择即完成；成员 Variant 由组配置决定，绝不进入第二级或伪造 default。
        settings.onModelChange({ modelId: selected.id, modelName: selected.name, variant: null })
        onMenuChange(null, true)
        return
      }
      const variants = variantIds(selected)
      if (variants.length <= 1) {
        settings.onModelChange({ modelId: selected.id, modelName: selected.name, variant: variants[0] ?? null })
        onMenuChange(null, true)
        return
      }
      setVariantModelId(selected.id)
      onMenuChange('variant')
      return
    }
    if (menu === 'variant' && variantTarget != null && variantIds(variantTarget).includes(id)) {
      settings.onModelChange({ modelId: variantTarget.id, modelName: variantTarget.name, variant: id })
      onMenuChange(null, true)
    }
  }

  function handleKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229) {
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      onMenuChange(null, true)
      return
    }
    if (menu === 'variant' && (event.key === 'ArrowLeft' || event.key === 'Backspace')) {
      event.preventDefault()
      event.stopPropagation()
      setVariantModelId(null)
      setLocalEffortModelId(null)
      onMenuChange('model')
      return
    }
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      event.stopPropagation()
      moveActive(event.key === 'ArrowDown' ? 1 : -1)
      return
    }
    if (event.key === 'Home' || event.key === 'End') {
      event.preventDefault()
      event.stopPropagation()
      const available = items.filter((item) => !item.disabled)
      setActiveId(event.key === 'Home' ? (available[0]?.id ?? '') : (available.at(-1)?.id ?? ''))
      return
    }
    if (event.key === 'Enter' && activeId) {
      event.preventDefault()
      event.stopPropagation()
      select(activeId)
    }
  }

  function moveActive(delta: number) {
    if (items.length === 0) {
      return
    }
    const available = items.filter((item) => !item.disabled)
    if (available.length === 0) {
      return
    }
    const currentIndex = Math.max(0, available.findIndex((item) => item.id === activeId))
    const nextIndex = (currentIndex + delta + available.length) % available.length
    setActiveId(available[nextIndex]?.id ?? '')
  }

  /** 当前生效项：Agent/model/variant 各自比对真实选择。 */
  function isCurrentItem(itemId: string): boolean {
    if (menu === 'model' && itemId === AGENT_DEFAULT_ITEM_ID) {
      return !settings.overrideActive
    }
    if (localModel != null && menu === 'model') {
      return settings.overrideActive === true && itemId === localModel.selection?.model
    }
    if (localModel != null && menu === 'variant' && localEffortTarget != null) {
      const selected = localModelChoice(itemId)
      return selected?.model === localEffortTarget.id
        && (selected?.effort ?? null) === (localModel.selection?.model === localEffortTarget.id
          ? localModel.selection.effort ?? localEffortTarget.defaultEffort
          : localEffortTarget.defaultEffort)
    }
    if (menu === 'agent') {
      return itemId === agent?.value
    }
    if (menu === 'model') {
      return settings.overrideActive === true && itemId === (modelSelection?.modelId ?? currentModel?.id)
    }
    const selectedModelMatches = modelSelection?.modelId
      ? variantTarget?.id === modelSelection.modelId
      : variantTarget?.name === modelSelection?.modelName
    return selectedModelMatches && itemId === modelSelection?.variant
  }

  return (
    <div ref={hostRef} className="thread-composer-controls">
      <ComposerControlSettingsButtons
        settings={settings}
        menu={menu}
        disabled={disabled}
        modelEnabled={localModel != null || selectableModels.length > 0 || settings.onUseAgentDefault != null}
        modelLabel={settings.modelLabel ?? modelLabelOf(settings, t)}
        onMenuChange={onMenuChange}
      />
      {menu == null ? null : (
        <ComposerControlMenuPanel
          menu={menu}
          items={items}
          activeId={activeId}
          query={query}
          listLabel={localModel != null && menu === 'model'
            ? t('ai.runtime.composer.localModelOptions')
            : localModel != null && menu === 'variant'
              ? t('ai.runtime.composer.localEffortOptions')
              : menuListLabel(menu, t)}
          backLabel={menu === 'variant'
            ? (localEffortTarget?.displayName ?? localEffortTarget?.id
              ?? (variantTarget == null ? t('ai.runtime.composer.model') : variantTarget.name))
            : null}
          search={menu === 'agent'
            ? {
              label: t('ai.runtime.composer.agentSearch'),
              placeholder: t('ai.runtime.composer.agentSearchPlaceholder'),
            }
            : menu === 'model' && localModel == null
              ? {
                label: t('ai.runtime.composer.modelSearch'),
                placeholder: t('ai.runtime.composer.modelSearchPlaceholder'),
              }
              : null}
          currentOf={isCurrentItem}
          listRef={listRef}
          searchRef={searchRef}
          onQueryChange={setQuery}
          onActiveIdChange={setActiveId}
          onSelect={select}
          onBack={() => {
            setVariantModelId(null)
            setLocalEffortModelId(null)
            onMenuChange('model')
          }}
          onKeyDown={handleKeyDown}
          notice={localModel != null && menu === 'model'
            ? localModelNotice(localModel.catalog, t, () => void localModel.catalog.refetch())
            : undefined}
        />
      )}
    </div>
  )
}

/** Composer 控件行提供 Agent 与模型/Variant 菜单。 */
function modelLabelOf(
  settings: ThreadComposerSettingsInput,
  t: (key: TranslationKey) => string,
): string {
  const selection = settings.modelSelection
  return selection?.modelName
    ? formatModelLabel(selection.modelName, selection.variant)
    : t('ai.runtime.composer.model')
}

function localModelItems(
  data: HarnessLocalModelsDTO | undefined,
  t: (key: TranslationKey) => string,
): SelectableItem[] {
  if (data?.kind !== 'OK') {
    return []
  }
  const grouped = new Map<string, { label: string; models: typeof data.models }>()
  const ungrouped: typeof data.models = []
  for (const model of data.models) {
    if (model.providerName == null && model.providerId == null) {
      ungrouped.push(model)
    } else {
      const key = model.providerId ?? model.providerName!
      const group = grouped.get(key) ?? { label: model.providerName ?? key, models: [] }
      group.models.push(model)
      grouped.set(key, group)
    }
  }
  const toItems = (model: typeof data.models[number], group: string) => ({
    id: model.id,
    label: model.displayName ?? model.id,
    group: { id: group, label: group },
    detail: model.disabledReason ?? undefined,
    badge: model.isDefault ? t('ai.runtime.composer.localRuntimeDefault') : undefined,
    disabled: model.disabledReason != null,
  })
  return [
    ...Array.from(grouped.values(), ({ label, models }) => models.map((model) => toItems(model, label))).flat(),
    ...ungrouped.map((model) => toItems(model, t('ai.runtime.composer.localUngrouped'))),
  ]
}

function localEffortLevels(model: HarnessLocalModelsDTO['models'][number]): string[] {
  return model.effortLevels.length > 0
    ? model.effortLevels
    : [model.defaultEffort].filter((effort): effort is string => effort != null)
}

function localEffortItems(
  model: HarnessLocalModelsDTO['models'][number],
  t: (key: TranslationKey) => string,
): SelectableItem[] {
  return localEffortLevels(model).map((effort) => ({
    id: JSON.stringify([model.id, effort]),
    label: effort,
    detail: effort === model.defaultEffort ? t('ai.runtime.composer.localDefaultEffort') : undefined,
  }))
}

function localModelChoice(id: string): { model: string; effort: string | null } | null {
  try {
    const parsed: unknown = JSON.parse(id)
    if (Array.isArray(parsed) && typeof parsed[0] === 'string'
      && (typeof parsed[1] === 'string' || parsed[1] === null)) {
      return { model: parsed[0], effort: parsed[1] }
    }
  } catch {
    return null
  }
  return null
}

function localModelNotice(
  query: ThreadLocalModelCatalog,
  t: (key: TranslationKey) => string,
  retry: () => void,
) {
  if (query.isPending) {
    return <div className="thread-composer-menu-notice"><LoadingIndicator size="sm" label={t('ai.runtime.composer.localLoading')} /></div>
  }
  if (query.isError) {
    return <div className="thread-composer-menu-notice" role="alert">
      <span>{query.error?.message ?? t('ai.runtime.composer.localLoadError')}</span>
      {query.isFetching ? <LoadingIndicator size="sm" label={t('ai.runtime.composer.localLoading')} /> : null}
      <Button variant="secondary" size="compact" disabled={query.isFetching} onClick={retry}>{t('shared.retry')}</Button>
    </div>
  }
  if (query.data?.kind === 'UNAUTHENTICATED' || query.data?.kind === 'UNSUPPORTED') {
    return <div className="thread-composer-menu-notice" role="status">
      <strong>{t(query.data.kind === 'UNAUTHENTICATED'
        ? 'ai.runtime.composer.localUnauthenticated'
        : 'ai.runtime.composer.localUnsupported')}</strong>
      {query.data.detail ? <span>{query.data.detail}</span> : null}
    </div>
  }
  if (query.data?.kind === 'OK' && query.data.models.length === 0) {
    return <div className="thread-composer-menu-notice">{t('ai.runtime.composer.localNoModels')}</div>
  }
  return null
}

function menuListLabel(
  menu: Exclude<ThreadComposerControlMenu, null>,
  t: (key: TranslationKey) => string,
): string {
  if (menu === 'agent') {
    return t('ai.runtime.draft.selectAgent')
  }
  if (menu === 'variant') {
    return t('ai.runtime.composer.variantOptions')
  }
  return t('ai.runtime.composer.modelOptions')
}

/** 菜单打开时：复位二级状态、定位游标到当前选择，并把焦点交给搜索框或列表。 */
