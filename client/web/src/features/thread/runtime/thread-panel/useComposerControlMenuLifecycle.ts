import { useEffect, useEffectEvent } from 'react'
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
  localEffortActiveId,
  listRef,
  searchRef,
  setActiveId,
}: {
  menu: ThreadComposerControlMenu
  settings: ThreadComposerSettingsInput
  currentModel: ThreadComposerModelOption | undefined
  variantTarget: ThreadComposerModelOption | null
  modelSelection: ThreadComposerModelSelection | null
  localEffortActiveId: string | undefined
  listRef: React.RefObject<HTMLUListElement | null>
  searchRef: React.RefObject<HTMLInputElement | null>
  setActiveId: (id: string) => void
}) {
  // 初始化只属于菜单打开或切换；目录与回调刷新不能覆盖用户正在浏览的选项。
  const initializeActiveId = useEffectEvent(() => {
    if (menu === 'agent') {
      setActiveId(settings.agent?.value ?? '')
    } else if (menu === 'model') {
      const localSelected = settings.localModel?.selection?.model ?? ''
      const agentDefault = settings.onUseAgentDefault != null ? '__agent_default__' : ''
      setActiveId(
        settings.onUseAgentDefault != null && !settings.overrideActive
          ? agentDefault
          : localSelected || currentModel?.id || agentDefault,
      )
    } else if (menu === 'variant' && localEffortActiveId !== undefined) {
      setActiveId(localEffortActiveId)
    } else if (menu === 'variant') {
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
  })

  useEffect(() => {
    if (menu == null) {
      return
    }
    initializeActiveId()
    const focusTimer = window.setTimeout(() => {
      // 二级菜单与 Local 模型菜单没有搜索框，焦点交给列表以接收方向键。
      ;(searchRef.current ?? listRef.current)?.focus({ preventScroll: true })
    }, 0)
    return () => window.clearTimeout(focusTimer)
  }, [listRef, menu, searchRef])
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
