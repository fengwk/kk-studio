import { assert, assertDecimalVersion } from '../lib/http.mjs'

// Business IDs use the same wire range as versions, but zero is not an identity.
export function assertEntityId(value, label) {
  assertDecimalVersion(value, label)
  assert(value !== '0', `${label} must be positive`)
  return value
}
