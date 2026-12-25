import { describe, expect, it } from 'vitest'
import {
  getString,
  hasExactKeys,
  hasOnlyFields,
  isFiniteNumber,
  isNonNegativeSafeInteger,
  isNullableText,
  isRecord,
  nonBlank,
  stringifyJson,
} from './value'

describe('value validators', () => {
  it('recognizes plain records but not arrays or null', () => {
    expect(isRecord({})).toBe(true)
    expect(isRecord([])).toBe(false)
    expect(isRecord(null)).toBe(false)
    expect(isRecord('x')).toBe(false)
  })

  it('allows only declared fields without requiring all of them', () => {
    expect(hasOnlyFields({ a: 1 }, ['a', 'b'])).toBe(true)
    expect(hasOnlyFields({ a: 1, b: 2 }, ['a'])).toBe(false)
    expect(hasExactKeys({ a: 1 }, ['a', 'b'])).toBe(false)
  })

  it('treats only null or non-blank strings as nullable text', () => {
    expect(isNullableText(null)).toBe(true)
    expect(isNullableText('x')).toBe(true)
    expect(isNullableText('   ')).toBe(false)
    expect(isNullableText(undefined)).toBe(false)
    expect(isNullableText(1)).toBe(false)
  })

  it('accepts only finite numbers', () => {
    expect(isFiniteNumber(1.5)).toBe(true)
    expect(isFiniteNumber(0)).toBe(true)
    expect(isFiniteNumber(Infinity)).toBe(false)
    expect(isFiniteNumber(NaN)).toBe(false)
    expect(isFiniteNumber('1')).toBe(false)
  })

  it('accepts only non-negative safe integers', () => {
    expect(isNonNegativeSafeInteger(0)).toBe(true)
    expect(isNonNegativeSafeInteger(Number.MAX_SAFE_INTEGER)).toBe(true)
    expect(isNonNegativeSafeInteger(-1)).toBe(false)
    expect(isNonNegativeSafeInteger(1.5)).toBe(false)
    expect(isNonNegativeSafeInteger(Number.MAX_SAFE_INTEGER + 1)).toBe(false)
    expect(isNonNegativeSafeInteger('1')).toBe(false)
  })

  it('serializes JSON display text safely', () => {
    expect(stringifyJson('{"ok":true}')).toBe('{"ok":true}')
    expect(stringifyJson({ ok: true })).toBe('{"ok":true}')
    expect(stringifyJson(null)).toBe('')
    expect(stringifyJson(undefined)).toBe('')
    expect(stringifyJson(42)).toBe('42')
    const circular: Record<string, unknown> = {}
    circular.self = circular
    expect(stringifyJson(circular)).toBe('')
  })

  it('extracts strings and non-blank strings', () => {
    expect(getString('ab')).toBe('ab')
    expect(getString(3)).toBe('')
    expect(nonBlank(' ab ')).toBe(true)
    expect(nonBlank('  ')).toBe(false)
  })
})
