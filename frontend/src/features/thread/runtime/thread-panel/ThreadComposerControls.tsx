import { useEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react'
import { formatModelLabel } from '@/features/catalog'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { ComposerControlMenuPanel } from '@/features/thread/runtime/thread-panel/ComposerControlMenuPanel'
import { ComposerControlSettingsButtons } from '@/features/thread/runtime/thread-panel/ComposerControlSettingsButtons'
import {
  useDismissOnPointerDownOutside,
  useMenuOpenEffect,
} from '@/features/thread/runtime/thread-panel/useComposerControlMenuLifecycle'
import type {
  ThreadComposerControlMenu,
  ThreadComposerModelOption,
  ThreadComposerSettingsInput,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'
import {
  menuItems,
  usableModels,
  variantIds,
  type SelectableItem,
} from '@/features/thread/runtime/thread-panel/composer-control-menus'
import './thread-composer-controls.css'

export type {
  ThreadComposerControlMenu,
  ThreadComposerModelOption,
  ThreadComposerModelSelection,
  ThreadComposerSettingsInput,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

/**
 * Composer 底栏的轻量 anchored menus。
 *
 * Permission 只有 Default/YOLO；Model 菜单直接使用全局唯一逻辑名。单 Model 存在多个
 * Variant 时进入第二级列表；组选择即完成，不提供组级 Variant 或伪造默认值。
 *
 * 本组件负责菜单的开合与选择分派；条目计算在 composer-control-menus.ts，listbox 的
 * 渲染在 ComposerControlMenuPanel 里。
 */
export function ThreadComposerControls({
  settings,
  menu,
  disabled,
  onMenuChange,
}: {
  settings: ThreadComposerSettingsInput
  menu: ThreadComposerControlMenu
  disabled: boolean
  onMenuChange: (menu: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => void
}) {
  const { t } = useI18n()
  const hostRef = useRef<HTMLDivElement>(null)
  const listRef = useRef<HTMLUListElement>(null)
  const searchRef = useRef<HTMLInputElement>(null)
  const [activeId, setActiveId] = useState('')
  const [query, setQuery] = useState('')
  const [variantModel, setVariantModel] = useState<ThreadComposerModelOption | null>(null)

  const local = settings.localModel
  const models = settings.models
  const modelSelection = settings.modelSelection
  const selectableModels = useMemo(() => usableModels(models), [models])
  const currentModel = models.find((model) => model.name === modelSelection?.modelName)
  const variantTarget = variantModel ?? currentModel ?? null
  const items = useMemo<SelectableItem[]>(() => menuItems({
    menu,
    models: selectableModels,
    query,
    variantTarget,
    t,
  }), [menu, query, selectableModels, t, variantTarget])

  useMenuOpenEffect({
    menu,
    settings,
    currentModel,
    variantTarget,
    modelSelection,
    models,
    listRef,
    searchRef,
    setActiveId,
    setQuery,
    setVariantModel,
  })

  useDismissOnPointerDownOutside(hostRef, menu, onMenuChange)

  // 查询过滤后游标可能落在不存在的行：回到第一项，避免 Enter 命中隐藏项。
  useEffect(() => {
    if (menu !== 'model') {
      return
    }
    if (items.some((item) => item.id === activeId)) {
      return
    }
    setActiveId(items[0]?.id ?? '')
  }, [activeId, items, menu])

  useEffect(() => {
    const active = listRef.current?.querySelector<HTMLElement>('[aria-selected="true"]')
    active?.scrollIntoView({ block: 'nearest' })
  }, [activeId])

  function select(id: string) {
    if (disabled) {
      return
    }
    if (menu === 'permission') {
      settings.onYoloChange(id === 'yolo')
      onMenuChange(null, true)
      return
    }
    if (menu === 'model') {
      const selected = models.find((model) => model.name === id)
      if (selected == null) {
        return
      }
      if (selected.type === 'GROUP') {
        // 组选择即完成；成员 Variant 由组配置决定，绝不进入第二级或伪造 default。
        settings.onModelChange({ modelName: selected.name, variant: null })
        onMenuChange(null, true)
        return
      }
      const variants = variantIds(selected)
      if (variants.length <= 1) {
        settings.onModelChange({ modelName: selected.name, variant: variants[0] ?? null })
        onMenuChange(null, true)
        return
      }
      setVariantModel(selected)
      onMenuChange('variant')
      return
    }
    if (menu === 'variant' && variantTarget != null && variantIds(variantTarget).includes(id)) {
      settings.onModelChange({ modelName: variantTarget.name, variant: id })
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
      setVariantModel(null)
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
      setActiveId(event.key === 'Home' ? (items[0]?.id ?? '') : (items.at(-1)?.id ?? ''))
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
    const currentIndex = Math.max(0, items.findIndex((item) => item.id === activeId))
    const nextIndex = (currentIndex + delta + items.length) % items.length
    setActiveId(items[nextIndex]?.id ?? '')
  }

  /** 当前生效项：permission/model/variant 各自比对真实选择。 */
  function isCurrentItem(itemId: string): boolean {
    if (menu === 'permission') {
      return itemId === (settings.yoloEnabled ? 'yolo' : 'default')
    }
    if (menu === 'model') {
      return itemId === modelSelection?.modelName
    }
    return variantTarget?.name === modelSelection?.modelName
      && itemId === modelSelection?.variant
  }

  return (
    <div ref={hostRef} className="thread-composer-controls">
      <ComposerControlSettingsButtons
        settings={settings}
        menu={menu}
        disabled={disabled}
        modelEnabled={selectableModels.length > 0}
        modelLabel={local
          ? [local.model.trim(), local.effort.trim()].filter(Boolean).join(' · ') || t('ai.runtime.composer.localOverride')
          : modelLabelOf(settings, t)}
        onMenuChange={onMenuChange}
      />
      {menu === 'local-model' && local ? (
        <div className="thread-composer-menu model thread-composer-local-override" role="dialog"
          aria-label={t('ai.runtime.composer.localOverride')} onKeyDown={event => {
            if (event.key === 'Escape') handleKeyDown(event)
          }}>
          <label>
            {t('ai.runtime.composer.localModel')}
            <TextInput autoFocus disabled={disabled} value={local.model} placeholder={t('ai.runtime.composer.agentDefault')}
              onChange={event => local.onChange('model', event.target.value)} />
          </label>
          <label>
            {t('ai.runtime.composer.localEffort')}
            <TextInput disabled={disabled} value={local.effort} placeholder={t('ai.runtime.composer.agentDefault')}
              onChange={event => local.onChange('effort', event.target.value)} />
          </label>
        </div>
      ) : menu == null || menu === 'local-model' ? null : (
        <ComposerControlMenuPanel
          menu={menu}
          items={items}
          activeId={activeId}
          query={query}
          listLabel={menuListLabel(menu, t)}
          backLabel={menu === 'variant'
            ? (variantTarget == null ? t('ai.runtime.composer.model') : variantTarget.name)
            : null}
          search={menu === 'model'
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
            setVariantModel(null)
            onMenuChange('model')
          }}
          onKeyDown={handleKeyDown}
        />
      )}
    </div>
  )
}

/** Composer 控件行提供权限与模型/Variant 菜单。 */
function modelLabelOf(
  settings: ThreadComposerSettingsInput,
  t: (key: TranslationKey) => string,
): string {
  const selection = settings.modelSelection
  return selection?.modelName
    ? formatModelLabel(selection.modelName, selection.variant)
    : t('ai.runtime.composer.model')
}

function menuListLabel(
  menu: Exclude<ThreadComposerControlMenu, null | 'local-model'>,
  t: (key: TranslationKey) => string,
): string {
  switch (menu) {
    case 'permission':
      return t('ai.runtime.composer.permissionOptions')
    case 'variant':
      return t('ai.runtime.composer.variantOptions')
    default:
      return t('ai.runtime.composer.modelOptions')
  }
}

/** 菜单打开时：复位二级状态、定位游标到当前选择，并把焦点交给搜索框或列表。 */
