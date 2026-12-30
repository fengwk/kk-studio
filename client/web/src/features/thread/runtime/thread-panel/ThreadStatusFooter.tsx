import { Fragment, useEffect, useRef, useState, type KeyboardEvent } from 'react'
import { X } from 'lucide-react'
import {
  FOOTER_SEGMENT_SEPARATOR,
  buildThreadStatusModel,
  type ThreadStatusModelInput,
} from '@/features/thread/runtime/thread-panel/thread-status-format'
import { ComposerControlMenuPanel } from '@/features/thread/runtime/thread-panel/ComposerControlMenuPanel'
import type { SelectableItem } from '@/features/thread/runtime/thread-panel/composer-control-menus'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import './thread-composer-controls.css'
import './thread-status-footer.css'

export interface ThreadStatusFooterProps extends ThreadStatusModelInput {
  permission?: {
    yoloEnabled: boolean
    disabled: boolean
    loading?: boolean
    error?: string | null
    onDismissError?: () => void
    onChange: (enabled: boolean) => void
  }
}

/** Thread status is always visible; permission changes are the only footer write action. */
export function ThreadStatusFooter({ permission, ...input }: ThreadStatusFooterProps) {
  const { t } = useI18n()
  const hostRef = useRef<HTMLDivElement>(null)
  const triggerRef = useRef<HTMLButtonElement>(null)
  const listRef = useRef<HTMLUListElement>(null)
  const searchRef = useRef<HTMLInputElement>(null)
  const [requestedOpen, setMenuOpen] = useState(false)
  const canChangePermission = permission != null && !permission.disabled
  const menuOpen = requestedOpen && canChangePermission
  const [activeId, setActiveId] = useState('')
  const { segments } = buildThreadStatusModel(input)
  const items: SelectableItem[] = [
    { id: 'default', label: t('ai.runtime.composer.permissionDefault') },
    { id: 'yolo', label: t('ai.runtime.composer.permissionYolo') },
  ]

  // Preserve every fact in the hover readout while the single visible line can shrink on mobile.
  const lineTitle = segments.map((segment) => segment.title).filter(Boolean).join('\n')
  const currentId = permission?.yoloEnabled ? 'yolo' : 'default'

  useEffect(() => {
    if (!canChangePermission) {
      setMenuOpen(false)
      return
    }
    if (!menuOpen) {
      return
    }
    setActiveId(currentId)
    listRef.current?.focus({ preventScroll: true })
    const dismissOutside = (event: MouseEvent) => {
      if (!hostRef.current?.contains(event.target as Node)) {
        setMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', dismissOutside)
    return () => document.removeEventListener('mousedown', dismissOutside)
  }, [canChangePermission, currentId, menuOpen])

  function closeMenu(restoreFocus: boolean) {
    setMenuOpen(false)
    if (restoreFocus) {
      triggerRef.current?.focus()
    }
  }

  function select(id: string) {
    if (permission == null || permission.disabled) {
      return
    }
    permission.onChange(id === 'yolo')
    closeMenu(true)
  }

  function handleMenuKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229) {
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      closeMenu(true)
      return
    }
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      const currentIndex = Math.max(0, items.findIndex((item) => item.id === activeId))
      const delta = event.key === 'ArrowDown' ? 1 : -1
      setActiveId(items[(currentIndex + delta + items.length) % items.length].id)
      return
    }
    if (event.key === 'Home' || event.key === 'End') {
      event.preventDefault()
      setActiveId(event.key === 'Home' ? items[0].id : items[items.length - 1].id)
      return
    }
    if (event.key === 'Enter' && activeId) {
      event.preventDefault()
      select(activeId)
    }
  }

  return (
    <footer className="thread-status-footer" aria-label={t('ai.runtime.thread.status')}>
      <div className="thread-status-line" title={lineTitle}>
        {segments.map((segment, index) => (
          <Fragment key={segment.key}>
            {index > 0 ? FOOTER_SEGMENT_SEPARATOR : null}
            <span>{segment.text}</span>
          </Fragment>
        ))}
      </div>
      {permission ? (
        <div ref={hostRef} className="thread-status-permission">
          <Button
            ref={triggerRef}
            size="compact"
            variant="secondary"
            className="thread-status-permission-trigger"
            aria-label={t('ai.runtime.composer.permission')}
            aria-haspopup="listbox"
            aria-expanded={menuOpen}
            disabled={permission.disabled}
            loading={permission.loading ?? false}
            onClick={() => setMenuOpen((open) => !open)}
          >
            {items.find((item) => item.id === currentId)?.label}
          </Button>
          {permission.error ? (
            <div className="thread-status-permission-error" role="alert">
              <span>{permission.error}</span>
              {permission.onDismissError && (
                <IconButton
                  className="thread-status-permission-error-dismiss"
                  label={t('ai.runtime.thread.dismissError')}
                  onClick={permission.onDismissError}
                >
                  <X aria-hidden="true" />
                </IconButton>
              )}
            </div>
          ) : null}
          {menuOpen ? (
            <ComposerControlMenuPanel
              menu="permission"
              items={items}
              activeId={activeId}
              query=""
              listLabel={t('ai.runtime.composer.permissionOptions')}
              backLabel={null}
              search={null}
              currentOf={(itemId) => itemId === currentId}
              listRef={listRef}
              searchRef={searchRef}
              onQueryChange={() => {}}
              onActiveIdChange={setActiveId}
              onSelect={select}
              onBack={() => {}}
              onKeyDown={handleMenuKeyDown}
            />
          ) : null}
        </div>
      ) : null}
    </footer>
  )
}
