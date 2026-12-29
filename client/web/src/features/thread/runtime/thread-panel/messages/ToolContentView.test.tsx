import { render, screen } from '@testing-library/react'
import { expect, it } from 'vitest'
import { ToolContentView } from './ToolContentView'

it('shows a text excerpt and download link for an inline file without creating a media preview', () => {
  const data = 'data:text/plain;base64,bm90ZXM='
  const { container } = render(<ToolContentView contents={[{ type: 'resource', attachment: {
    type: 'file', name: 'notes.txt', mime: 'text/plain', data, preview: 'Excerpt from notes',
  } }]} />)
  expect(screen.getByText('Excerpt from notes')).toBeVisible()
  expect(screen.getByRole('link')).toHaveAttribute('href', data)
  expect(container.querySelector('img, video, audio')).toBeNull()
  expect(screen.queryByText(data)).not.toBeInTheDocument()
})
