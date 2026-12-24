import { useEffect, useRef, useState, type RefObject } from 'react'
import type { DebugViewTab } from '@/features/thread/runtime/thread-panel/thread-debug-view'

/**
 * Debug 视图的页签状态：哪一列可见、进入详情时的焦点与关闭后返回的事件页签。
 *
 * 详情由事件行或历史预览打开；关闭事件详情后切回事件页签，并把可见焦点还给列表。
 * 这一状态机与三列的渲染无关，因此独立成一个 hook。
 */
export function useDebugViewNavigation({
  selectedEventId,
  onSelectedEventIdChange,
  layoutMode,
  bodyRef,
}: {
  selectedEventId: string | null
  onSelectedEventIdChange: (eventId: string | null) => void
  layoutMode: 'wide' | 'narrow'
  bodyRef: RefObject<HTMLDivElement | null>
}) {
  const detailCloseBtnRef = useRef<HTMLButtonElement>(null)
  const detailPanelRef = useRef<HTMLElement>(null)
  const pendingDetailFocusRef = useRef(false)

  // Tab 状态 (默认事件列)
  const [activeTab, setActiveTab] = useState<DebugViewTab>(() => {
    if (selectedEventId != null) {
      return 'detail'
    }
    return 'events'
  })

  useEffect(() => {
    pendingDetailFocusRef.current = selectedEventId != null
    if (selectedEventId != null) {
      setActiveTab('detail')
    }
  }, [selectedEventId])

  useEffect(() => {
    // 异步初选可能挂载在隐藏列中，且初始 listbox 聚焦会覆盖子组件聚焦。
    // 等详情页签真正显示后处理一次；roving 导航不会再从页签抢焦点。
    if (activeTab === 'detail' && pendingDetailFocusRef.current) {
      pendingDetailFocusRef.current = false
      if (layoutMode === 'narrow') {
        if (detailCloseBtnRef.current) {
          detailCloseBtnRef.current.focus({ preventScroll: true })
        } else {
          detailPanelRef.current?.focus({ preventScroll: true })
        }
      }
    }
  }, [activeTab, layoutMode, selectedEventId])

  function handleCloseDetail() {
    if (selectedEventId != null) {
      onSelectedEventIdChange(null)
    }
    setActiveTab('events')

    // 恢复可见焦点到事件列表
    requestAnimationFrame(() => {
      // 默认让 listbox 获得焦点，绝不尝试 focus 没有 tabIndex 的 option div
      bodyRef.current?.focus({ preventScroll: true })
    })
  }

  function handleSelectEvent(id: string) {
    setActiveTab('detail')
    if (layoutMode === 'wide') {
      // wide 模式下保持 listbox 获焦，便于后续连续按 Arrow 导航
      bodyRef.current?.focus({ preventScroll: true })
    }
    onSelectedEventIdChange(id)
  }

  return {
    activeTab,
    setActiveTab,
    detailCloseBtnRef,
    detailPanelRef,
    handleCloseDetail,
    handleSelectEvent,
  }
}
