import { request } from '@/shared/api/client'
import type { HarnessSystemSectionDTO } from '@/shared/api/generated/contracts'

export function getSystemSection(sessionId: string, entryId: string, section: string, signal?: AbortSignal): Promise<HarnessSystemSectionDTO> {
  return request('GET /api/harness/sessions/{sessionId}/entries/{entryId}/system/{section}', {
    path: { sessionId, entryId, section },
  }, { signal })
}
