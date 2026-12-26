import { act, renderHook } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { usePluginValuesEditor } from './usePluginValuesEditor'

describe('usePluginValuesEditor field drafts', () => {
  it('keeps number drafts only while invalid and writes valid raw tokens straight to valuesJson', () => {
    const { result } = renderHook(() =>
      usePluginValuesEditor({ initialValuesJson: '{"decimal":1.25,"count":3}' }),
    )
    const decimalKey = JSON.stringify(['decimal'])
    const countKey = JSON.stringify(['count'])

    act(() => result.current.editor.onNumberDraftChange(['decimal'], decimalKey, '1.', false))
    expect(result.current.fieldDrafts[decimalKey]).toBe('1.')
    expect(result.current.fieldErrors[decimalKey]).toBeDefined()
    expect(result.current.valuesJson).toBe('{"decimal":1.25,"count":3}')

    act(() => result.current.editor.onNumberDraftChange(['decimal'], decimalKey, '1.50', false))
    expect(result.current.fieldDrafts).toEqual({})
    expect(result.current.fieldErrors).toEqual({})
    expect(result.current.valuesJson).toContain('"decimal":1.50')

    act(() => result.current.editor.onNumberDraftChange(['count'], countKey, '-', true))
    expect(result.current.fieldDrafts[countKey]).toBe('-')
    act(() => result.current.editor.onNumberDraftChange(['count'], countKey, '-12', true))
    expect(result.current.fieldDrafts).toEqual({})
    expect(result.current.valuesJson).toContain('"count":-12')
  })

  it('keeps raw JSON container drafts only while invalid without reformatting valid text', () => {
    const { result } = renderHook(() =>
      usePluginValuesEditor({ initialValuesJson: '{"tags":["a"]}' }),
    )
    const tagsKey = JSON.stringify(['tags'])
    const formatted = '[\n  "a",\n  "b"\n]'

    act(() => result.current.editor.onRawSnippetChange(['tags'], tagsKey, '["a",', 'array'))
    expect(result.current.fieldDrafts[tagsKey]).toBe('["a",')
    expect(result.current.fieldErrors[tagsKey]).toBeDefined()

    act(() => result.current.editor.onRawSnippetChange(['tags'], tagsKey, formatted, 'array'))
    expect(result.current.fieldDrafts).toEqual({})
    expect(result.current.fieldErrors).toEqual({})
    expect(result.current.valuesJson).toContain(formatted)
  })
})
