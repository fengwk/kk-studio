import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { describe, expect, it, vi } from 'vitest'
import { StringTagInput } from './StringTagInput'

describe('StringTagInput', () => {
  it('updates pending text, commits it on Enter, and removes committed tags', async () => {
    const user = userEvent.setup()

    function ControlledStringTagInput() {
      const [value, setValue] = useState(['first'])
      return (
        <StringTagInput
          id="tags"
          label="Tags"
          value={value}
          onChange={setValue}
        />
      )
    }

    render(<ControlledStringTagInput />)
    const input = screen.getByRole('textbox', { name: 'Tags' })

    await user.type(input, ' second{Enter}')
    expect(screen.getByText('first')).toBeInTheDocument()
    expect(screen.getByText('second')).toBeInTheDocument()
    expect(input).toHaveValue('')

    await user.click(screen.getByRole('button', { name: '移除 first' }))
    expect(screen.queryByText('first')).not.toBeInTheDocument()
    expect(screen.getByText('second')).toBeInTheDocument()
  })

  it('keeps one raw draft in value without losing trailing spaces while typing', async () => {
    const user = userEvent.setup()
    const changes: string[][] = []

    function ControlledStringTagInput() {
      const [value, setValue] = useState<string[]>(['first'])
      return (
        <StringTagInput
          id="tags"
          label="Tags"
          value={value}
          onChange={(next) => {
            changes.push(next)
            setValue(next)
          }}
        />
      )
    }

    render(<ControlledStringTagInput />)
    const input = screen.getByRole<HTMLInputElement>('textbox', { name: 'Tags' })
    await user.click(input)
    await user.type(input, ' second ')
    expect(input).toHaveValue(' second ')
    expect(changes.at(-1)).toEqual(['first', ' second '])
    expect(input.selectionStart).toBe(8)
  })

  it('keeps rejected pending text for submit validation and clears the error after correction', async () => {
    const user = userEvent.setup()
    const changes: string[][] = []

    function ControlledStringTagInput() {
      const [value, setValue] = useState<string[]>([])
      return (
        <StringTagInput
          id="tags"
          label="Tags"
          value={value}
          onChange={(next) => {
            changes.push(next)
            setValue(next)
          }}
          validateEntry={(entry) => entry === 'bad' ? 'Bad entries are not allowed' : undefined}
        />
      )
    }

    render(<ControlledStringTagInput />)
    const input = screen.getByRole('textbox', { name: 'Tags' })

    await user.type(input, 'bad')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    await user.keyboard('{Enter}')
    expect(input).toHaveValue('bad')
    expect(screen.queryByText('bad')).not.toBeInTheDocument()
    expect(changes.at(-1)).toEqual(['bad'])
    expect(screen.getByRole('alert')).toHaveTextContent('Bad entries are not allowed')
    expect(input).toHaveAttribute('aria-describedby', 'tags-error')

    await user.clear(input)
    await user.type(input, 'good{Enter}')
    expect(screen.getByText('good')).toBeInTheDocument()
    expect(input).toHaveValue('')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('marks stored invalid tags and shows the first validator message', () => {
    render(
      <StringTagInput
        id="tags"
        label="Tags"
        value={['bad', 'also-bad']}
        onChange={() => {}}
        validateEntry={(entry) => entry === 'bad' ? 'Bad saved entry' : 'Later error'}
      />,
    )

    expect(screen.getByText('bad').parentElement).toHaveClass('is-invalid')
    expect(screen.getByRole('alert')).toHaveTextContent('Bad saved entry')
  })

  it('does not commit a partial value while composing with an IME', () => {
    function ComposingInput() {
      const [value, setValue] = useState<string[]>([])
      return <StringTagInput id="tags" label="Tags" value={value} onChange={setValue} validateEntry={() => 'Invalid'} />
    }
    render(<ComposingInput />)
    const input = screen.getByRole('textbox', { name: 'Tags' })
    fireEvent.input(input, { target: { value: '拼' }, isComposing: true })
    fireEvent.keyDown(input, { key: 'Enter', isComposing: true })
    expect(screen.queryByRole('alert')).toBeNull()
    expect(input).toHaveValue('拼')
    fireEvent.keyDown(input, { key: 'Enter' })
    expect(screen.getByRole('alert')).toHaveTextContent('Invalid')
  })

  it('retains invalid pasted text instead of creating a tag', () => {
    function PastedInput() {
      const [value, setValue] = useState<string[]>([])
      return (
        <StringTagInput
          id="tags"
          label="Tags"
          value={value}
          onChange={setValue}
          validateEntry={() => 'Pasted value is invalid'}
        />
      )
    }
    render(<PastedInput />)

    const input = screen.getByRole('textbox', { name: 'Tags' })
    fireEvent.input(input, { target: { value: 'bad' }, inputType: 'insertFromPaste' })

    expect(input).toHaveValue('bad')
    expect(screen.queryByText('bad')).not.toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent('Pasted value is invalid')
  })

  it('ignores whitespace-only paste without creating a permanent blank tag when validateEntry is set', () => {
    const changes: string[][] = []
    function PastedInput() {
      const [value, setValue] = useState<string[]>(['first'])
      return (
        <StringTagInput
          id="tags"
          label="Tags"
          value={value}
          onChange={(next) => {
            changes.push(next)
            setValue(next)
          }}
          validateEntry={(entry) => entry === 'bad' ? 'Invalid' : undefined}
        />
      )
    }
    render(<PastedInput />)

    const input = screen.getByRole('textbox', { name: 'Tags' })
    fireEvent.input(input, { target: { value: '   ' }, inputType: 'insertFromPaste' })

    expect(input).toHaveValue('')
    expect(changes).toEqual([])
    expect(screen.getAllByRole('button', { name: /^移除 / })).toHaveLength(1)
  })

  it.each([false, true])('preserves native selection on paste (validate: %s)', async (validate) => {
    const user = userEvent.setup()
    function ControlledInput() {
      const [value, onChange] = useState<string[]>([])
      return <StringTagInput id="tags" label="Tags" value={value} onChange={onChange}
        validateEntry={validate ? (entry) => entry.startsWith('/') ? undefined : 'Use an absolute path' : undefined} />
    }
    render(<ControlledInput />)
    const input = screen.getByRole<HTMLInputElement>('textbox', { name: 'Tags' })
    await user.type(input, '/etc/old.md')
    input.setSelectionRange(5, 8)
    await user.paste('new')
    if (!validate) {
      expect(input).toHaveValue('/etc/new.md')
      await user.keyboard('{Enter}')
    } else {
      expect(input).toHaveValue('')
    }
    expect(screen.getByText('/etc/new.md')).toBeInTheDocument()
  })

  it('uses the submit-time error when validators have no specific message', () => {
    render(
      <StringTagInput
        id="tags"
        label="Tags"
        value={[]}
        onChange={() => {}}
        error="Correct the submitted value"
      />,
    )

    expect(screen.getByRole('alert')).toHaveTextContent('Correct the submitted value')
    expect(screen.getByRole('textbox', { name: 'Tags' })).toHaveAttribute('aria-invalid', 'true')
  })

  it('exposes invalid and described-by state and disables input when max is reached', () => {
    render(
      <StringTagInput
        id="tags"
        label="Tags"
        value={['first']}
        onChange={() => {}}
        max={1}
        invalid
        describedBy="tags-error"
      />,
    )

    const input = screen.getByRole('textbox', { name: 'Tags' })
    expect(input).toHaveAttribute('id', 'tags')
    expect(input).toHaveAttribute('aria-invalid', 'true')
    expect(input).toHaveAttribute('aria-describedby', 'tags-error')
    expect(input).toBeDisabled()
  })

  it('splits comma-separated pasted items when validateEntry is provided', () => {
    function ControlledStringTagInput() {
      const [value, setValue] = useState<string[]>([])
      return (
        <StringTagInput
          id="tags"
          label="Extensions"
          value={value}
          onChange={setValue}
          validateEntry={(entry) => entry.startsWith('.') ? undefined : 'Must start with dot'}
        />
      )
    }
    render(<ControlledStringTagInput />)
    const input = screen.getByRole('textbox', { name: 'Extensions' })
    fireEvent.input(input, { target: { value: '.ts, .tsx' }, inputType: 'insertFromPaste' })

    expect(screen.getByText('.ts')).toBeInTheDocument()
    expect(screen.getByText('.tsx')).toBeInTheDocument()
    expect(input).toHaveValue('')
  })

  it('keeps only the failing pasted item in pending and surfaces duplicate errors instead of joining remaining text', () => {
    function ControlledStringTagInput() {
      const [value, setValue] = useState(['search'])
      return (
        <StringTagInput
          id="tags"
          label="Tools"
          value={value}
          onChange={setValue}
          validateEntry={(entry, previous) => previous.includes(entry) ? `Duplicate ${entry}` : undefined}
        />
      )
    }
    render(<ControlledStringTagInput />)
    const input = screen.getByRole('textbox', { name: 'Tools' })
    fireEvent.input(input, { target: { value: 'fetch, search, write' }, inputType: 'insertFromPaste' })

    expect(screen.getByText('fetch')).toBeInTheDocument()
    expect(screen.getByText('write')).toBeInTheDocument()
    expect(input).toHaveValue('search')
    expect(screen.getByRole('alert')).toHaveTextContent('Duplicate search')
  })

  it('does not leave stranded pending text when pasting hits max', async () => {
    const user = userEvent.setup()
    function MaxTagInput() {
      const [value, setValue] = useState(['a'])
      return <StringTagInput id="tags" label="Tags" value={value} onChange={setValue} max={2} />
    }
    render(<MaxTagInput />)
    const input = screen.getByRole('textbox', { name: 'Tags' })
    fireEvent.input(input, { target: { value: 'b, c, d' }, inputType: 'insertFromPaste' })

    expect(screen.getByText('a')).toBeInTheDocument()
    expect(screen.getByText('b')).toBeInTheDocument()
    expect(input).toBeDisabled()
    expect(input).toHaveValue('')

    await user.click(screen.getByRole('button', { name: '移除 a' }))
    expect(screen.queryByText('c, d')).not.toBeInTheDocument()
    expect(input).not.toBeDisabled()
  })

  it('clears stale pending text and keeps all items when value is reset externally', async () => {
    const user = userEvent.setup()
    function ResettableStringTagInput() {
      const [value, setValue] = useState(['alpha'])
      return (
        <>
          <StringTagInput
            id="tags"
            label="Tags"
            value={value}
            onChange={setValue}
            validateEntry={(entry) => entry === 'bad' ? 'Invalid' : undefined}
          />
          <button type="button" onClick={() => setValue(['alpha', 'beta'])}>Reset</button>
        </>
      )
    }
    render(<ResettableStringTagInput />)
    const input = screen.getByRole('textbox', { name: 'Tags' })
    await user.type(input, 'bad{Enter}')
    expect(input).toHaveValue('bad')

    await user.click(screen.getByRole('button', { name: 'Reset' }))
    expect(screen.getByText('alpha')).toBeInTheDocument()
    expect(screen.getByText('beta')).toBeInTheDocument()
    expect(input).toHaveValue('')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })
})

it('keeps keyboard focus on the moved skill through the boundary', async () => {
  const user = userEvent.setup()
  const onChange = vi.fn()
  function Skills() {
    const [value, setValue] = useState(['a', 'b', 'c'])
    return <StringTagInput id="skills" label="Skills" value={value} candidates={[]} reorderable
      onChange={next => { onChange(next); setValue(next) }} />
  }
  render(<Skills />)
  const up = () => screen.getByRole('button', { name: '上移 c' })
  up().focus()
  await user.keyboard('{Enter}')
  expect(onChange).toHaveBeenNthCalledWith(1, ['a', 'c', 'b'])
  expect(up()).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(onChange).toHaveBeenNthCalledWith(2, ['c', 'a', 'b'])
  expect(up()).toBeDisabled()
  expect(screen.getByRole('button', { name: '下移 c' })).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(onChange).toHaveBeenNthCalledWith(3, ['a', 'c', 'b'])
})

it.each([true, false])('only references mounted candidates (empty library: %s)', async empty => {
  const user = userEvent.setup()
  const props = { id: 'skills', label: 'Skills', value: [], onChange: vi.fn(),
    candidateEmptyText: 'Empty', candidateNoMatchText: 'No matches' }
  const candidates = [{ name: 'alpha' }]
  const { rerender } = render(<StringTagInput {...props} candidates={empty ? [] : candidates} />)
  const input = screen.getByRole('combobox')
  await user.click(input)
  if (!empty) await user.keyboard('{ArrowDown}z')
  expect(screen.getByRole('status')).toHaveTextContent(empty ? 'Empty' : 'No matches')
  expect(input).toHaveAttribute('aria-expanded', 'false')
  expect(input).not.toHaveAttribute('aria-controls')
  expect(input).not.toHaveAttribute('aria-activedescendant')
  rerender(<StringTagInput {...props} candidates={candidates} />)
  await user.clear(input)
  await user.keyboard('{ArrowDown}')
  expect(screen.queryByRole('status')).not.toBeInTheDocument()
  expect(input).toHaveAttribute('aria-expanded', 'true')
  expect(input).toHaveAttribute('aria-controls', screen.getByRole('listbox').id)
  expect(input).toHaveAttribute('aria-activedescendant', screen.getByRole('option').id)
  expect(props.onChange).not.toHaveBeenCalled()
})

// 达到上限后已展开的候选列表随输入一起关闭，不能继续添加。
it('closes the candidates once the limit is reached', async () => {
  const user = userEvent.setup()
  const changes: string[][] = []
  function Limited() {
    const [value, setValue] = useState<string[]>([])
    return <StringTagInput id="limited" label="Skills" max={1} value={value}
      candidates={[{ name: 'alpha' }, { name: 'beta' }]}
      onChange={next => { changes.push(next); setValue(next) }} />
  }
  render(<Limited />)
  await user.click(screen.getByRole('combobox', { name: 'Skills' }))
  await user.click(screen.getByRole('option', { name: 'alpha' }))
  expect(screen.queryByRole('option', { name: 'beta' })).not.toBeInTheDocument()
  expect(changes).toEqual([['alpha']])
})
