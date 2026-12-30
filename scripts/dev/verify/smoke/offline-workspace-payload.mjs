import path from 'node:path'
import { canonicalId } from '../e2e/lib/http.mjs'

/** A null contents opens the workspace without enqueuing a first turn. */
export function buildOfflineSessionRequest({ title, environmentId, cwd, agentId, marker = null, ...unexpected }) {
  if (Object.keys(unexpected).length > 0) {
    throw new TypeError(`unexpected option: ${Object.keys(unexpected).join(', ')}`)
  }
  if (!path.isAbsolute(cwd) && !path.win32.isAbsolute(cwd)) {
    throw new TypeError('cwd must be absolute')
  }
  return {
    title,
    folderId: null,
    environmentId: canonicalId(environmentId, 'environmentId'),
    workspaceMode: 'EXISTING',
    cwd,
    agentId: canonicalId(agentId, 'agentId'),
    contents: marker === null ? null : [{ type: 'TEXT', text: marker }],
  }
}
