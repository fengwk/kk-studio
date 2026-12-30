import { executeFetch } from './client'

const uuid = /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i
export const operationLabels = {
  'thread.delete': 'cli.thread.delete',
  'space.delete': 'cli.space.delete',
  'space.transfer': 'cli.space.transfer',
  'group.remove': 'cli.group.remove',
  'schedule.remove': 'cli.schedule.remove',
  'user.environment.share': 'cli.user.environment.share',
  'user.agent.delete': 'cli.user.agent.delete',
  'user.environment.delete': 'cli.user.environment.delete',
  'user.provider.delete': 'cli.user.provider.delete',
  'user.model.delete': 'cli.user.model.delete',
  'user.model-group.delete': 'cli.user.model-group.delete',
  'user.mcp.delete': 'cli.user.mcp.delete',
  'user.skill-package.delete': 'cli.user.skill-package.delete',
} as const

interface CliConfirmationDTO {
  operation: keyof typeof operationLabels
  targetId: string
  name: string
  recipientId: string | null
  lastBranch: boolean | null
  expiresAt: number
}

function path(id: string) {
  if (!uuid.test(id)) throw new Error('Invalid request ID')
  return `/api/me/cli-confirmations/${id}`
}

function validId(value: unknown) {
  return typeof value === 'string' && /^[1-9]\d*$/.test(value)
}

export async function getCliConfirmation(id: string, signal: AbortSignal) {
  const detail = await executeFetch<CliConfirmationDTO>(path(id), { signal })
  const { operation, targetId, name, recipientId, lastBranch, expiresAt } = detail
  const needsRecipient = operation === 'space.transfer' || operation === 'user.environment.share'
  if (typeof operation !== 'string' || !Object.hasOwn(operationLabels, operation) || !validId(targetId) || typeof name !== 'string' || !name.length
    || !Number.isSafeInteger(expiresAt) || expiresAt <= Date.now()
    || (needsRecipient ? !validId(recipientId) : recipientId !== null)
    || (operation === 'thread.delete' ? typeof lastBranch !== 'boolean' : lastBranch !== null)) {
    throw new Error('Invalid confirmation request')
  }
  return detail
}

export async function confirmCli(id: string, name: string, signal: AbortSignal) {
  const { confirmation } = await executeFetch<{ confirmation: string }>(path(id), { method: 'POST', body: { name }, signal })
  if (typeof confirmation !== 'string' || !uuid.test(confirmation)) throw new Error('Invalid confirmation response')
  return confirmation
}
