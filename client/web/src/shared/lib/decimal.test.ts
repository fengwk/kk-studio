import { expect, it } from 'vitest'
import {
  CANONICAL_DECIMAL,
  CANONICAL_POSITIVE_DECIMAL,
  compareDecimal,
  isCanonicalDecimal,
  isCanonicalNonNegativeSigned64,
  isCanonicalPositiveSigned64,
} from './decimal'

it('orders decimal strings numerically without losing precision', () => {
  expect(compareDecimal('9', '10')).toBe(-1)
  expect(compareDecimal('10', '9')).toBe(1)
  expect(compareDecimal('10', '10')).toBe(0)
  expect(compareDecimal('9007199254740993', '9007199254740992')).toBe(1)
})

it('validates canonical decimal strings and signed 64-bit bounds', () => {
  expect(CANONICAL_DECIMAL.test('123')).toBe(true)
  expect(CANONICAL_DECIMAL.test('01')).toBe(false)
  expect(CANONICAL_POSITIVE_DECIMAL.test('0')).toBe(false)
  expect(CANONICAL_POSITIVE_DECIMAL.test('1')).toBe(true)
  expect(isCanonicalDecimal('0')).toBe(true)
  expect(isCanonicalDecimal('123')).toBe(true)
  expect(isCanonicalDecimal('01')).toBe(false)
  expect(isCanonicalDecimal('-1')).toBe(false)
  expect(isCanonicalDecimal(null)).toBe(false)
  expect(isCanonicalPositiveSigned64('1')).toBe(true)
  expect(isCanonicalPositiveSigned64('9223372036854775807')).toBe(true)
  expect(isCanonicalPositiveSigned64('9223372036854775808')).toBe(false)
  expect(isCanonicalPositiveSigned64('0')).toBe(false)
  expect(isCanonicalNonNegativeSigned64('0')).toBe(true)
  expect(isCanonicalNonNegativeSigned64('9223372036854775807')).toBe(true)
  expect(isCanonicalNonNegativeSigned64('9223372036854775808')).toBe(false)
  expect(isCanonicalNonNegativeSigned64('01')).toBe(false)
})
