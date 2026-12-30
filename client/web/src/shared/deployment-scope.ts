import { isCanonicalUuid } from './lib/uuid'

// Pin one deployment for this document. In-flight writes must never switch namespaces.
let deploymentId: string | undefined

export function bindDeployment(value: unknown): boolean {
  if (!isCanonicalUuid(value)) throw new Error('Invalid deployment ID')
  if (deploymentId !== undefined && deploymentId !== value) return false
  deploymentId = value
  return true
}

export function getDeploymentId(): string {
  if (!deploymentId) throw new Error('Deployment not initialized')
  return deploymentId
}

export function scopedStorageKey(key: string): string {
  return `kk-studio:${getDeploymentId()}:${key}`
}
