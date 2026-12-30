import { executeFetch } from './client'

export async function readDeployment(signal?: AbortSignal) {
  const response = await executeFetch<{ deploymentId: string }>('/api/auth/deployment', { signal })
  return response.deploymentId
}
