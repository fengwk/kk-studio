import type { ReactNode } from 'react'
import { useMenuKeyboard } from './useMenuKeyboard'
import './Menu.css'

export interface MenuItem {
  label: string
  icon?: ReactNode
  onSelect: () => void
  disabled?: boolean
}

interface MenuProps {
  items: MenuItem[]
  onClose: () => void
  returnFocusTo?: HTMLElement | null
  placement?: 'above-start' | 'below-end'
}

export function Menu({ items, onClose, returnFocusTo, placement }: MenuProps) {
  function close() {
    returnFocusTo?.focus()
    onClose()
  }
  const keyboard = useMenuKeyboard(true, close)

  return (
    <div {...keyboard} className="ui-menu" data-placement={placement} role="menu" tabIndex={-1}>
      {items.map((item) => (
        <button key={item.label} type="button" role="menuitem" tabIndex={-1} data-ui-focus="row"
          disabled={item.disabled} onClick={() => { close(); item.onSelect() }}>
          {item.icon && <span className="ui-menu-icon" aria-hidden="true">{item.icon}</span>}
          {item.label}
        </button>
      ))}
    </div>
  )
}
