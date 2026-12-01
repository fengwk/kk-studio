import { useEffect, type PointerEvent as ReactPointerEvent } from 'react'

const ACTIVE_TYPING_WINDOW_MS = 800
const RECENT_TOUCH_WINDOW_MS = 500

const BLOCKING_OVERLAY_SELECTOR = [
  '.modal-backdrop',
  '[aria-modal="true"]',
  '[role="alertdialog"]',
  '[role="dialog"]',
  'dialog[open]',
  '[role="menu"]',
  '.workspace-inbox-popup',
  '.workspace-space-popup',
  '.ws-pane-menu',
  '[role="listbox"]:not(.thread-events)',
  '.thread-composer-menu',
].join(', ')

let refCount = 0
let lastTyping: { target: Element; at: number } | null = null
let composing = false
let nativeDragging = false
let lastTouchAt = 0
let teardownListeners: (() => void) | null = null

function editableRoot(node: EventTarget | null): Element | null {
  if (!(node instanceof Element)) return null
  if (node.tagName === 'INPUT' || node.tagName === 'TEXTAREA' || node.tagName === 'SELECT') {
    return node
  }
  if (node instanceof HTMLElement && node.isContentEditable) {
    return node.closest('[contenteditable="true"], [contenteditable=""]') ?? node
  }
  return null
}

function isActivelyTyping(activeElement: Element | null): boolean {
  if (composing) return true
  const root = editableRoot(activeElement)
  if (!root || !lastTyping) return false
  if (lastTyping.target !== root && !root.contains(lastTyping.target)) return false
  return Date.now() - lastTyping.at < ACTIVE_TYPING_WINDOW_MS
}

function installListeners() {
  if (teardownListeners || typeof document === 'undefined') return
  const controller = new AbortController()
  const options = { capture: true, signal: controller.signal }

  const recordTyping = (target: EventTarget | null) => {
    const root = editableRoot(target)
    if (root) lastTyping = { target: root, at: Date.now() }
  }

  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') {
      lastTyping = null
      composing = false
      return
    }
    if (event.key === 'Tab' || event.ctrlKey || event.metaKey || event.altKey) return
    if (
      event.isComposing
      || event.key.length === 1
      || event.key === 'Backspace'
      || event.key === 'Delete'
      || event.key === 'Enter'
      || event.key === 'Process'
    ) {
      recordTyping(event.target)
    }
  }, options)

  document.addEventListener('beforeinput', (event) => {
    recordTyping(event.target)
  }, options)

  document.addEventListener('input', (event) => {
    recordTyping(event.target)
  }, options)

  document.addEventListener('compositionstart', (event) => {
    composing = true
    recordTyping(event.target)
  }, options)

  document.addEventListener('compositionend', (event) => {
    composing = false
    recordTyping(event.target)
  }, options)

  document.addEventListener('focusout', (event) => {
    composing = false
    const root = editableRoot(event.target)
    if (root && lastTyping && (lastTyping.target === root || root.contains(lastTyping.target))) {
      lastTyping = null
    }
  }, options)

  document.addEventListener('dragstart', () => {
    nativeDragging = true
  }, options)

  const clearDrag = () => {
    nativeDragging = false
  }
  document.addEventListener('dragend', clearDrag, options)
  document.addEventListener('drop', clearDrag, options)

  document.addEventListener('pointerdown', (event) => {
    if (event.pointerType === 'touch') lastTouchAt = Date.now()
  }, options)

  document.addEventListener('touchstart', () => {
    lastTouchAt = Date.now()
  }, { ...options, passive: true })

  teardownListeners = () => {
    controller.abort()
    teardownListeners = null
    lastTyping = null
    composing = false
    nativeDragging = false
    lastTouchAt = 0
  }
}

export function usePointerFocusTracking() {
  useEffect(() => {
    refCount += 1
    if (refCount === 1) installListeners()
    return () => {
      refCount = Math.max(0, refCount - 1)
      if (refCount === 0) teardownListeners?.()
    }
  }, [])
}

export function canMovePointerFocus(event: PointerEvent | ReactPointerEvent<HTMLElement>): boolean {
  const target = event.currentTarget
  if (!(target instanceof HTMLElement) || !target.isConnected || target.hasAttribute('hidden')) {
    return false
  }
  if (event.pointerType !== 'mouse') return false
  if (typeof window !== 'undefined' && typeof window.matchMedia === 'function' && window.matchMedia('(hover: none)').matches) {
    return false
  }
  if (lastTouchAt > 0 && Date.now() - lastTouchAt < RECENT_TOUCH_WINDOW_MS) return false
  if ((event.buttons ?? 0) !== 0 || nativeDragging) return false
  if (document.querySelector('[data-tree-dragging], [data-tree-drop], [data-resizing="true"]') != null) return false
  if (target.closest('[inert]') != null) return false
  if (document.querySelector(BLOCKING_OVERLAY_SELECTOR) != null) return false
  if (document.querySelector('[data-tree-editing]') != null) return false

  const activeEl = document.activeElement
  if (activeEl instanceof Element && activeEl.closest('form, [data-tree-editing], .canvas-text-editor') != null) {
    return false
  }
  if (isActivelyTyping(activeEl)) return false
  return true
}
