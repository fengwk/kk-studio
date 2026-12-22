import { expect, it } from 'vitest'
import { isAcceptingExecutionInput, isExecutionConverged } from './thread-execution-status'

it.each([
  ['RUNNING', true, false], ['WAITING', true, false],
  ['EXIT_PENDING', false, false], ['IDLE', false, true],
  [null, false, false], [undefined, false, false],
] as const)('classifies %s execution facts', (status, accepts, converged) => {
  expect(isAcceptingExecutionInput(status)).toBe(accepts)
  expect(isExecutionConverged(status)).toBe(converged)
})
