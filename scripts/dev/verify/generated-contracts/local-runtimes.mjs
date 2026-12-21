// Runtime types are reviewed with the bridge. They say nothing about a particular host's installation.
import { readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../../', import.meta.url))
const source = 'environment/localagent-bridge/runtime-ids.json'
const ids = JSON.parse(readFileSync(resolve(root, source), 'utf8'))
if (!Array.isArray(ids) || !ids.length || new Set(ids).size !== ids.length ||
    ids.some(id => typeof id !== 'string' || !/^[a-z][a-z0-9-]{0,15}$/.test(id))) {
  throw new Error(`Invalid or duplicate runtime ID in ${source}`)
}
const check = process.argv.includes('--check')
function emit(path, content) {
  const file = resolve(root, path)
  const expected = `// Code generated from ${source}; DO NOT EDIT.\n${content}`
  if (!check) writeFileSync(file, expected)
  else if (readFileSync(file, 'utf8') !== expected) throw new Error(`Stale ${path}; rerun ${process.argv[1]}`)
}

emit('client/web/src/shared/api/generated/local-runtimes.ts', `export const LOCAL_RUNTIMES = [
${ids.map(id => `  '${id}',`).join('\n')}
] as const
`)
emit('environment/internal/localagent/runtime_ids.go', `
package localagent

var runtimeIDs = []string{
${ids.map(id => `\t"${id}",`).join('\n')}
}
`)
emit('environment/internal/protocol/runtime_limits.go', `
package protocol

const maxLocalRuntimeProbeRuntimes = ${ids.length}
`)
emit('server/harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/LocalRuntimeIds.java', `package fun.fengwk.kkstudio.harness.environment;

import java.util.List;

public final class LocalRuntimeIds {
  public static final List<String> ALL =
      List.of(
${ids.map(id => `          "${id}"`).join(',\n')});

  private LocalRuntimeIds() {}
}
`)

if (check) {
  const sql = readFileSync(resolve(root, 'server/schema/src/main/resources/db/migration/V1__schema.sql'), 'utf8')
  const checkList = sql.match(/create table local_thread_binding\s*\([^;]*?check\s*\(runtime in\s*\(([^)]+)\)/i)?.[1]
  const allowed = checkList?.split(',').map(token => token.trim()).sort()
  if (!allowed || allowed.join(',') !== ids.map(id => `'${id}'`).sort().join(',')) {
    throw new Error('local_thread_binding.runtime must accept exactly the reviewed local runtime IDs')
  }
}
