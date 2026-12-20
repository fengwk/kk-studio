import { useState } from 'react'
import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { SkillNameInput } from './SkillNameInput'

beforeEach(() => setLocale('en-US'))

function ControlledSkillInput({
  initial = [],
  candidates = [],
}: {
  initial?: string[]
  candidates?: { name: string; description?: string }[]
}) {
  const [value, setValue] = useState(initial)
  return (
    <SkillNameInput
      id="skills"
      label="Skills"
      value={value}
      onChange={setValue}
      candidates={candidates}
      candidateStatus={{ attempted: true, total: 1 }}
      placeholder="Search or enter a skill name"
    />
  )
}

describe('SkillNameInput', () => {
  it('filters candidates, selects with the keyboard, and hides selected names', async () => {
    const user = userEvent.setup()
    render(<ControlledSkillInput candidates={[
      { name: 'Git Helper', description: 'Repository workflow' },
      { name: 'review', description: 'Review changes' },
    ]} />)
    const input = screen.getByRole('combobox', { name: 'Skills' })
    await user.click(input)
    expect(screen.getAllByRole('option').map(option => option.textContent)).toEqual([
      'Git HelperRepository workflow',
      'reviewReview changes',
    ])

    await user.type(input, 'rev')
    expect(screen.getAllByRole('option').map(option => option.textContent)).toEqual(['reviewReview changes'])
    await user.keyboard('{ArrowDown}{Enter}')
    expect(input).toHaveValue('')
    expect(screen.getByText('review')).toBeInTheDocument()

    await user.click(input)
    expect(screen.getAllByRole('option').map(option => option.textContent)).toEqual(['Git HelperRepository workflow'])
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument()
  })

  it('splits multiline paste on line breaks, keeps commas and spaces in names, and preserves order', async () => {
    const user = userEvent.setup()
    render(<ControlledSkillInput />)
    const input = screen.getByRole('combobox', { name: 'Skills' })

    fireEvent.paste(input, {
      clipboardData: { getData: () => ' Git Helper \n\nreview\n' },
    })
    expect(input).toHaveValue('')
    expect(screen.getByText('Git Helper')).toBeInTheDocument()
    expect(screen.getByText('review')).toBeInTheDocument()

    await user.type(input, 'a,b c')
    expect(input).toHaveValue('a,b c')
    await user.keyboard('{Enter}')
    expect(screen.getByText('a,b c')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Move a,b c up' }))
    const tags = screen.getAllByRole('button', { name: /^Remove / }).map(button => button.getAttribute('aria-label'))
    expect(tags).toEqual(['Remove Git Helper', 'Remove a,b c', 'Remove review'])
  })

  it('rejects duplicates, control characters, and oversized names without dropping entered text', async () => {
    const user = userEvent.setup()
    render(<ControlledSkillInput initial={['review']} />)
    const input = screen.getByRole('combobox', { name: 'Skills' })

    await user.type(input, 'review{Enter}')
    expect(screen.getByRole('alert')).toHaveTextContent('unique: review')
    expect(input).toHaveValue('review')

    await user.clear(input)
    fireEvent.change(input, { target: { value: 'bad\u0007name' } })
    await user.keyboard('{Enter}')
    expect(screen.getByRole('alert')).toHaveTextContent('must not contain control characters')
    expect(input).toHaveValue('bad\u0007name')

    await user.clear(input)
    fireEvent.change(input, { target: { value: 'x'.repeat(129) } })
    await user.keyboard('{Enter}')
    expect(screen.getByRole('alert')).toHaveTextContent('at most 128 characters')
    expect(input).toHaveValue('x'.repeat(129))
  })
})
