import { expect, it } from 'vitest'
import { compareDecimal } from './decimal'

it('orders decimal strings numerically without losing precision', () => {
  expect(compareDecimal('9', '10')).toBe(-1)
  expect(compareDecimal('10', '9')).toBe(1)
  expect(compareDecimal('10', '10')).toBe(0)
  expect(compareDecimal('9007199254740993', '9007199254740992')).toBe(1)
})
