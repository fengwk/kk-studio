import { useEffect, type RefObject } from 'react'
import type { PaneFocusIntent } from '@/features/workspace/pane-target'

const BLOCKING_OVERLAY_SELECTOR = [
  '.modal-backdrop',
  '[aria-modal="true"]',
  '[role="alertdialog"]',
  'dialog[open]',
  '[role="menu"]',
  '.workspace-inbox-popup',
  '[role="listbox"]:not(.thread-events)',
].join(', ')

export function hasActiveUiOverlay(root: ParentNode = document): boolean {
  return root.querySelector(BLOCKING_OVERLAY_SELECTOR) != null
}

export function isExternalFocusedElement(allowedRoot: HTMLElement | null): boolean {
  const activeElement = document.activeElement
  if (!activeElement || activeElement === document.body || activeElement === document.documentElement) {
    return false
  }
  return !allowedRoot || !allowedRoot.contains(activeElement)
}

export function isComposerEditorTarget(
  target: EventTarget | null,
  scopeRoot: HTMLElement | null,
): boolean {
  if (!(target instanceof Element) || !scopeRoot) {
    return false
  }
  const editor = target.closest('.composer-editor')
  return editor != null && scopeRoot.contains(editor)
}

/**
 * 守护跨异步加载的一次回焦请求：加载或等待可编辑期间一旦切走窗格或操作其他控件，立即作废。
 */
export function usePaneFocusIntentGuard({
  focusIntent,
  active,
  rootRef,
  onInvalidate,
}: {
  focusIntent: PaneFocusIntent | undefined
  active: boolean
  rootRef: RefObject<HTMLElement | null>
  onInvalidate?: (token: number) => void
}) {
  const token = focusIntent?.token
  useEffect(() => {
    if (token == null) {
      return
    }
    if (!active) {
      onInvalidate?.(token)
      return
    }
    const invalidateOnExternalAction = (event: Event) => {
      if (!isComposerEditorTarget(event.target, rootRef.current)) {
        onInvalidate?.(token)
      }
    }
    document.addEventListener('pointerdown', invalidateOnExternalAction, true)
    document.addEventListener('focusin', invalidateOnExternalAction, true)
    return () => {
      document.removeEventListener('pointerdown', invalidateOnExternalAction, true)
      document.removeEventListener('focusin', invalidateOnExternalAction, true)
    }
  }, [active, onInvalidate, rootRef, token])
}
