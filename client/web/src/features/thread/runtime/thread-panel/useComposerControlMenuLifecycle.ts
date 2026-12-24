import { useEffect, useRef } from 'react'
import { variantIds } from '@/features/thread/runtime/thread-panel/composer-control-menus'
import type {
  ThreadComposerControlMenu,
  ThreadComposerModelOption,
  ThreadComposerModelSelection,
  ThreadComposerSettingsInput,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

export function useMenuOpenEffect({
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
}: {
  menu: ThreadComposerControlMenu
  settings: ThreadComposerSettingsInput
  currentModel: ThreadComposerModelOption | undefined
  variantTarget: ThreadComposerModelOption | null
  modelSelection: ThreadComposerModelSelection | null
  models: readonly ThreadComposerModelOption[]
  listRef: React.RefObject<HTMLUListElement | null>
  searchRef: React.RefObject<HTMLInputElement | null>
  setActiveId: (id: string) => void
  setQuery: (query: string) => void
  setVariantModel: (model: ThreadComposerModelOption | null) => void
}) {
  const previousMenuRef = useRef<ThreadComposerControlMenu>(menu)
  useEffect(() => {
    const previousMenu = previousMenuRef.current
    previousMenuRef.current = menu
    if (menu == null) {
      setVariantModel(null)
      setQuery('')
      return
    }
    if (menu === 'agent') {
      if (previousMenu !== 'agent') {
        setVariantModel(null)
        setQuery('')
      }
      setActiveId(settings.agent?.value ?? '')
    } else if (menu === 'model') {
      if (previousMenu === 'agent') {
        setQuery('')
      }
      const localSelected = settings.localModel?.selection?.model ?? ''
      const agentDefault = settings.onUseAgentDefault != null ? '__agent_default__' : ''
      setActiveId(
        settings.onUseAgentDefault != null && !settings.overrideActive
          ? agentDefault
          : localSelected || currentModel?.id || agentDefault,
      )
    } else {
      const variants = variantTarget == null ? [] : variantIds(variantTarget)
      const selectedModelMatches = modelSelection?.modelId
        ? variantTarget?.id === modelSelection.modelId
        : variantTarget?.name === modelSelection?.modelName
      const selected =
        selectedModelMatches
          && variants.includes(modelSelection?.variant ?? '')
          ? modelSelection?.variant ?? ''
          : variantTarget?.config?.defaultVariant
      setActiveId(selected && variants.includes(selected) ? selected : (variants[0] ?? ''))
    }
    const focusTimer = window.setTimeout(() => {
      if (menu === 'model' || menu === 'agent') {
        searchRef.current?.focus({ preventScroll: true })
        return
      }
      listRef.current?.focus({ preventScroll: true })
    }, 0)
    return () => window.clearTimeout(focusTimer)
  }, [
    currentModel,
    listRef,
    menu,
    settings.localModel?.selection?.model,
    settings.onUseAgentDefault,
    settings.overrideActive,
    modelSelection?.modelId,
    modelSelection?.modelName,
    modelSelection?.variant,
    models,
    searchRef,
    setActiveId,
    setQuery,
    setVariantModel,
    settings.agent?.value,
    variantTarget,
  ])
}

/** 菜单打开时点击 host 之外即关闭。 */
export function useDismissOnPointerDownOutside(
  hostRef: React.RefObject<HTMLDivElement | null>,
  menu: ThreadComposerControlMenu,
  onMenuChange: (menu: ThreadComposerControlMenu) => void,
) {
  useEffect(() => {
    if (menu == null) {
      return
    }
    const handlePointerDown = (event: MouseEvent) => {
      if (!hostRef.current?.contains(event.target as Node)) {
        onMenuChange(null)
      }
    }
    document.addEventListener('mousedown', handlePointerDown)
    return () => document.removeEventListener('mousedown', handlePointerDown)
  }, [hostRef, menu, onMenuChange])
}
