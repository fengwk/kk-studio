import { describe, expect, it } from 'vitest'
import { nullableString } from './realtime-values'

describe('nullableString', () => {
  it('accepts explicit strings and null while rejecting missing or non-text values', () => {
    expect(nullableString('text')).toBe('text')
    expect(nullableString(null)).toBeNull()
    expect(nullableString(undefined)).toBeUndefined()
    expect(nullableString(7)).toBeUndefined()
    expect(nullableString({})).toBeUndefined()
  })
})
