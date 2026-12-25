import { moduleDependencies } from './modules.mjs'
import { platformLayerByRoot, platformRoot } from './packages.mjs'
import { javaStringLiterals, mainJavaFiles, mainJavaRoots } from './support/java.mjs'
import { isWithin } from './support/repository.mjs'
import { schemaSqlPath } from './support/schema.mjs'

/**
 * 表只由归属包写入。跨包读表视同引用归属包，遵守与 import 相同的分层方向；私有表不允许跨包读取。
 * 前缀映射只有这一份，schema 中的每张表都必须能命中。
 */
const tableOwners = [
  ['temp_upload', `${platformRoot}/temp`],
  ['studio_user', `${platformRoot}/account`],
  ['login_session', `${platformRoot}/account`],
  ['agent', `${platformRoot}/catalog/definition`],
  ['skill', `${platformRoot}/catalog/skill`],
  ['builtin_model_', `${platformRoot}/harness/builtin/store`],
  ['canvas_', 'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas'],
  ['chat_space', 'server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace'],
  ['cluster_', `${platformRoot}/cluster`],
  ['durable_work', 'server/work/src/main/java/fun/fengwk/kkstudio/work'],
  ['environment', `${platformRoot}/environment`],
  ['harness_', `${platformRoot}/harness/store`],
  ['local_', `${platformRoot}/harness/local`],
  ['model', `${platformRoot}/catalog/model`],
  ['plugin_', `${platformRoot}/pluginhost/persistence`],
  ['provider', `${platformRoot}/catalog/provider`],
  ['realtime_', `${platformRoot}/harness/realtime`],
  ['session_', `${platformRoot}/storage/persistence`],
  ['storage_', `${platformRoot}/storage/persistence`],
  ['system_setting', `${platformRoot}/settings`],
]
const privateTablePrefixes = ['builtin_model_', 'local_', 'login_session']
const sqlTableReference =
  /\b(from|join|update|insert\s+into|delete\s+from)\s+([a-z_][a-z0-9_]*)\b/gi

export function tableOwner(table) {
  return tableOwners.find(([rule]) =>
    typeof rule === 'string' ? table.startsWith(rule) : rule.test(table),
  )?.[1]
}

/** Platform 文件或包所在的层；Platform 之外返回 NaN，任何层级比较都不成立。 */
function platformLayer(relativePath) {
  return isWithin(relativePath, platformRoot)
    ? platformLayerByRoot[relativePath.slice(platformRoot.length + 1).split('/', 1)[0]]
    : Number.NaN
}

function modulePathFor(relativePath) {
  let match = null
  for (const modulePath of Object.keys(moduleDependencies)) {
    if (isWithin(relativePath, modulePath) && (!match || modulePath.length > match.length)) {
      match = modulePath
    }
  }
  return match
}

export function checkTableOwnership(context) {
  const schema = context.read(schemaSqlPath)
  if (!schema) {
    context.addError(`missing schema: ${schemaSqlPath}`)
  }
  for (const match of schema.matchAll(
    /create\s+table\s+(?:if\s+not\s+exists\s+)?([a-z_][a-z0-9_]*)/giu,
  )) {
    const table = match[1].toLowerCase()
    if (!tableOwner(table)) {
      context.addError(`schema table has no owner in tableOwners: ${table}`)
    }
  }

  for (const relativePath of mainJavaFiles(context, [...mainJavaRoots, 'server/work'])) {
    const source = context.read(relativePath)
    const modulePath = modulePathFor(relativePath)
    const dependsOnWork =
      Array.isArray(moduleDependencies[modulePath]) && moduleDependencies[modulePath].includes('work')
    for (const literal of javaStringLiterals(source)) {
      for (const match of literal.text.matchAll(sqlTableReference)) {
        const operation = match[1].toLowerCase().replace(/\s+/gu, ' ')
        const table = match[2].toLowerCase()
        const owner = tableOwner(table)
        if (!owner || isWithin(relativePath, owner)) {
          continue
        }
        const readOnly = operation === 'from' || operation === 'join'
        // Work-dependent modules may only read durable_work for environment affinity filtering.
        if (table === 'durable_work' && readOnly && dependsOnWork) {
          continue
        }
        const isPrivate = privateTablePrefixes.some((prefix) => table.startsWith(prefix))
        if (readOnly && !isPrivate && platformLayer(relativePath) >= platformLayer(owner)) {
          continue
        }
        const line = literal.line + literal.text.slice(0, match.index).split('\n').length - 1
        context.addError(
          `${relativePath}:${line}: ${table} is owned by ${owner} and cannot be used here (${operation})`,
        )
      }
    }
  }
}
