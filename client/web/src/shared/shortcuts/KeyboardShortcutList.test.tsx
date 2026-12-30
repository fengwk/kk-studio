import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { KeyboardShortcutList } from '@/shared/shortcuts/KeyboardShortcutList'
import { SHORTCUT_CATALOG, SHORTCUT_SCOPE_ORDER, SHORTCUT_SCOPE_TITLE_KEYS } from '@/shared/shortcuts/shortcut-catalog'
import { setLocale, translate } from '@/shared/i18n'

describe('KeyboardShortcutList', () => {
  it('groups the single fact source by scope in the frozen order', () => {
    render(<KeyboardShortcutList />)
    const groups = screen.getAllByRole('listitem').filter((item) => item.matches('.shortcut-group'))
    expect(groups.map((group) => group.querySelector('.shortcut-group-title')?.textContent)).toEqual(
      ['应用', 'Thread', '调试'],
    )
    expect(groups.map((group) => group.querySelector('.shortcut-group-list')?.children.length)).toEqual(
      SHORTCUT_SCOPE_ORDER.map((scope) =>
        SHORTCUT_CATALOG.filter((definition) => definition.scope === scope).length,
      ),
    )
  })

  it('renders every row with keys, label and description resolved from i18n', () => {
    setLocale('en-US')
    render(<KeyboardShortcutList />)
    const groups = screen.getAllByRole('listitem').filter((item) => item.matches('.shortcut-group'))
    expect(groups).toHaveLength(SHORTCUT_SCOPE_ORDER.length)
    for (const [index, scope] of SHORTCUT_SCOPE_ORDER.entries()) {
      const group = within(groups[index]!)
      expect(group.getByRole('heading').textContent).toBe(translate(SHORTCUT_SCOPE_TITLE_KEYS[scope]))
      // Esc 和方向键跨组重复，必须按组内行序核对，不能按键面查找首项。
      const rows = group.getAllByRole('listitem')
      const definitions = SHORTCUT_CATALOG.filter((item) => item.scope === scope)
      expect(rows).toHaveLength(definitions.length)
      for (const [position, definition] of definitions.entries()) {
        const row = rows[position]!
        const label = row.querySelector('.shortcut-label')?.textContent
        const description = row.querySelector('.shortcut-description')?.textContent
        expect(label).not.toMatch(/⟦missing/)
        expect(description).not.toMatch(/⟦missing/)
        expect(label).toBe(translate(definition.labelKey))
        expect(description).toBe(translate(definition.descriptionKey))
        expect(row.querySelector('.shortcut-keys')?.textContent).toBe(definition.keys)
      }
    }
  })

  it('is a pure read-only catalog without search or selection', () => {
    const { container } = render(<KeyboardShortcutList />)
    expect(screen.queryByRole('searchbox')).not.toBeInTheDocument()
    expect(screen.queryByRole('option')).not.toBeInTheDocument()
    const list = container.querySelector('.shortcut-list')
    expect(list).not.toBeNull()
    expect(within(list as HTMLElement).queryByRole('button')).not.toBeInTheDocument()
    expect(within(list as HTMLElement).queryByRole('textbox')).not.toBeInTheDocument()
  })
})
