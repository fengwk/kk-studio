import { render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { CatalogRuntimeContext } from '@/features/catalog/CatalogRuntimeContext'
import type { CatalogPageController } from '@/features/catalog/useCatalogPageController'
import { setLocale } from '@/shared/i18n'
import { ResourceEditorDialog } from './ai-extension'

vi.mock('@/features/catalog/AiConsoleResourceEditorModal', () => ({
  ResourceEditorModal: () => null,
}))

it('shows the resource editor loading card in a portal without moving focus', () => {
  setLocale('en-US')
  const controller = { resourceEditorModal: { modal: {} } } as CatalogPageController
  const { container, rerender } = render(<button type="button">New resource</button>)
  const opener = screen.getByRole('button', { name: 'New resource' })
  opener.focus()

  rerender(
    <>
      <button type="button">New resource</button>
      <CatalogRuntimeContext.Provider value={controller}>
        <ResourceEditorDialog />
      </CatalogRuntimeContext.Provider>
    </>,
  )

  const status = screen.getByRole('status')
  expect(status).toHaveTextContent('Loading resource editor')
  expect(status.closest('.modal-backdrop')?.parentElement).toBe(document.body)
  expect(container).not.toContainElement(status)
  expect(document.querySelector('.state-block')).not.toBeInTheDocument()
  expect(opener).toHaveFocus()
})
