import { moduleDependencies } from './modules.mjs'
import { tableOwner } from './tables.mjs'
import { javaStringLiterals, mainJavaFiles } from './support/java.mjs'
import { isWithin } from './support/repository.mjs'
import { outsideFencedCode } from './support/markdown.mjs'
import { normalizeSqlType, schemaModel, schemaSqlPath } from './support/schema.mjs'

/**
 * 拥有表的模块：外键只能指向本模块或其 moduleDependencies 依赖的模块拥有的表，字段说明写在模块文档中。
 */
const schemaModules = [
  { root: 'server/work', module: 'server/work', artifact: 'work', doc: 'docs/server/work.md' },
  {
    root: 'server/platform/runtime',
    module: 'server/platform/runtime',
    artifact: 'platform-runtime',
    doc: 'docs/server/platform/data-model.md',
  },
  {
    root: 'server/apps/chat-space',
    module: 'server/apps/chat-space',
    artifact: 'chat-space',
    doc: 'docs/server/chat-space/data-model.md',
  },
]

function schemaModuleForTable(table) {
  const owner = tableOwner(table)
  return owner ? (schemaModules.find((candidate) => isWithin(owner, candidate.root)) ?? null) : null
}

function schemaModuleMayReference(from, to) {
  return from === to || moduleDependencies[from.module].includes(to.artifact)
}

function markdownTableCells(row) {
  const cells = []
  let current = ''
  const body = row.slice(1, row.endsWith('|') ? -1 : undefined)
  for (let index = 0; index < body.length; index++) {
    if (body[index] === '\\' && body[index + 1] === '|') {
      current += '|'
      index++
    } else if (body[index] === '|') {
      cells.push(current.trim())
      current = ''
    } else {
      current += body[index]
    }
  }
  cells.push(current.trim())
  return cells
}

/** 文档中 `### \`table\`` 标题下字段表的列名、类型与说明。 */
function parseDocumentedTableColumns(markdownSource) {
  const tables = new Map()
  let currentTable = null
  let seenHeaderSep = false
  let tableFinished = false
  outsideFencedCode(markdownSource)
    .split(/\r?\n/u)
    .forEach((line, index) => {
      const trimmed = line.trim()
      const headingMatch = trimmed.match(/^#{3,4}\s+`([a-z_][a-z0-9_]*)`\s*$/u)
      if (headingMatch) {
        currentTable = headingMatch[1].toLowerCase()
        if (!tables.has(currentTable)) {
          tables.set(currentTable, [])
        }
        seenHeaderSep = false
        tableFinished = false
        return
      }
      if (/^#{1,6}\s+/u.test(trimmed)) {
        currentTable = null
        seenHeaderSep = false
        tableFinished = false
        return
      }
      if (!currentTable || tableFinished) {
        return
      }
      if (/^\|\s*---/u.test(trimmed)) {
        seenHeaderSep = true
        return
      }
      if (!seenHeaderSep) {
        return
      }
      if (!trimmed.startsWith('|')) {
        if (tables.get(currentTable).length > 0) {
          tableFinished = true
        }
        return
      }
      const cells = markdownTableCells(trimmed)
      const name = cells[0]?.match(/^`([a-z_][a-z0-9_]*)`$/u)
      if (name) {
        tables.get(currentTable).push({
          name: name[1].toLowerCase(),
          type: cells[1] ?? '',
          description: cells[3] ?? '',
          line: index + 1,
        })
      }
    })
  return tables
}

/** 字段文档与 V1 基线逐列一致：列集合、类型和说明（= SQL 列注释）。 */
export function checkSchemaDocumentColumns(context) {
  const { source, tables, columnComments } = schemaModel(context)
  if (!source) {
    return
  }
  const expectedByDoc = new Map(schemaModules.map((candidate) => [candidate.doc, new Map()]))
  for (const [table, { columns }] of tables.entries()) {
    const docPath = schemaModuleForTable(table)?.doc
    if (!docPath) {
      context.addError(`schema table has no mapped documentation file: ${table}`)
      continue
    }
    expectedByDoc.get(docPath).set(table, columns)
  }

  for (const [docPath, expectedTables] of expectedByDoc.entries()) {
    const documentedTables = parseDocumentedTableColumns(context.read(docPath))
    for (const [table, expectedColumns] of expectedTables.entries()) {
      if (!documentedTables.has(table)) {
        context.addError(`${docPath}: missing table column spec for '${table}'`)
        continue
      }
      const documentedColumns = documentedTables.get(table)
      const documentedNames = new Set(documentedColumns.map((column) => column.name))
      const missingColumns = [...expectedColumns.keys()].filter((column) => !documentedNames.has(column))
      const extraColumns = documentedColumns
        .map((column) => column.name)
        .filter((column) => !expectedColumns.has(column))
      if (missingColumns.length > 0) {
        context.addError(
          `${docPath}: table '${table}' missing columns from V1__schema.sql: ${missingColumns.join(', ')}`,
        )
      }
      if (extraColumns.length > 0) {
        context.addError(
          `${docPath}: table '${table}' lists unknown columns not in V1__schema.sql: ${extraColumns.join(', ')}`,
        )
      }
      for (const documented of documentedColumns) {
        const expected = expectedColumns.get(documented.name)
        if (!expected) {
          continue
        }
        const documentedType = normalizeSqlType(documented.type.replace(/^`|`$/gu, ''))
        if (documentedType !== expected.type) {
          context.addError(
            `${docPath}:${documented.line}: ${table}.${documented.name} 类型 must be the SQL type \`${expected.type}\``,
          )
        }
        const comment = columnComments.get(`${table}.${documented.name}`)
        if (comment !== undefined && documented.description !== comment) {
          context.addError(`${docPath}:${documented.line}: ${table}.${documented.name} 说明 must equal the SQL column comment`)
        }
      }
    }
    for (const documentedTable of documentedTables.keys()) {
      if (!expectedTables.has(documentedTable)) {
        context.addError(`${docPath}: documents unowned or unknown SQL table '${documentedTable}'`)
      }
    }
  }
}

const cjkText = /[\u3400-\u9fff]/u
const sqlTimestampColumn = /^timestamptz\(3\) not null default current_timestamp$/u
const sqlStatementHead =
  /;|\b(?:update\s+([a-z_][a-z0-9_]*)\s+(?:(?:as\s+)?(?!set\b)[a-z_][a-z0-9_]*\s+)?set|insert\s+into\s+([a-z_][a-z0-9_]*)|delete\s+from)\b/giu

/**
 * 生产代码中原地更新表的语句：UPDATE 的全文与 upsert 的 do update 部分，各自截止到下一条语句开头。
 * 以 `+` 拼接的相邻字面量合并为一条。
 */
function productionSqlUpdates(context) {
  const updates = []
  for (const relativePath of mainJavaFiles(context)) {
    const source = context.read(relativePath)
    const statements = []
    for (const literal of javaStringLiterals(source)) {
      const previous = statements.at(-1)
      if (previous && /^\s*\+\s*$/u.test(source.slice(previous.end, literal.start))) {
        previous.text += literal.text
        previous.end = literal.end
      } else {
        statements.push({ ...literal })
      }
    }
    for (const statement of statements) {
      const heads = [...statement.text.matchAll(sqlStatementHead)]
      heads.forEach((head, index) => {
        const text = statement.text.slice(head.index, heads[index + 1]?.index ?? statement.text.length)
        const location = `${relativePath}:${statement.line + statement.text.slice(0, head.index).split('\n').length - 1}`
        if (head[1]) {
          updates.push({ table: head[1].toLowerCase(), text, location })
          return
        }
        const upsert = head[2] ? text.search(/\bdo\s+update\s+set\b/iu) : -1
        if (upsert >= 0) {
          updates.push({ table: head[2].toLowerCase(), text: text.slice(upsert), location })
        }
      })
    }
  }
  return updates
}

// Only top-level SET targets count, not comparisons in expressions or later clauses.
function setsUpdatedAt(text) {
  const tokens = /--[^\n]*|\/\*[\s\S]*?\*\/|'(?:''|[^'])*'|"(?:""|[^"])*"|\w+|\S/gu
  let depth = 0
  let target = false
  let updatedAt = false
  for (const [token] of text.matchAll(tokens)) {
    if (token.startsWith('--') || token.startsWith('/*')) continue
    if (token === '(' || token === '[') depth++
    if (depth === 0) {
      if (/^(?:where|from|returning)$/iu.test(token)) return false
      if (updatedAt && token === '=') return true
      updatedAt = target && (/^updated_at$/iu.test(token) || token === '"updated_at"')
      target = /^set$/iu.test(token) || token === ','
    }
    if (token === ')' || token === ']') depth--
  }
  return false
}

/**
 * 基线约定：外键沿模块依赖方向并显式声明删除规则；无外键的引用列说明理由；
 * 每张表有 created_at，原地更新的表有 updated_at 且生产 UPDATE 都维护它；表与列都有中文注释。
 */
export function checkSchemaConventions(context) {
  const { source, tables, foreignKeys, tableComments, columnComments } = schemaModel(context)
  if (!source) {
    return
  }
  const foreignKeyColumns = new Set()
  for (const foreignKey of foreignKeys) {
    const label = `${foreignKey.table}(${foreignKey.columns.join(', ')}) -> ${foreignKey.refTable}`
    const location = `${schemaSqlPath}:${foreignKey.line}`
    foreignKey.columns.forEach((column) => foreignKeyColumns.add(`${foreignKey.table}.${column}`))
    const from = schemaModuleForTable(foreignKey.table)
    const to = schemaModuleForTable(foreignKey.refTable)
    if (from && to && !schemaModuleMayReference(from, to)) {
      context.addError(`${location}: foreign key ${label} points from ${from.root} to ${to.root} against module dependencies`)
    }
    if (!foreignKey.onDelete) {
      context.addError(`${location}: foreign key ${label} must declare on delete`)
    } else if (foreignKey.onDelete === 'set default') {
      context.addError(`${location}: foreign key ${label} must not use on delete set default`)
    }
  }
  source.split('\n').forEach((line, index, lines) => {
    if (/on\s+delete\s+no\s+action/iu.test(line.replace(/--.*$/u, ''))) {
      if (!lines.slice(Math.max(0, index - 3), index + 1).some((text) => text.includes('-- 语句末检查'))) {
        context.addError(`${schemaSqlPath}:${index + 1}: on delete no action needs a preceding '-- 语句末检查：' reason`)
      }
    }
  })

  const updatesByTable = new Map()
  for (const update of productionSqlUpdates(context)) {
    if (tables.has(update.table)) {
      updatesByTable.set(update.table, [...(updatesByTable.get(update.table) ?? []), update])
    }
  }
  for (const [table, { columns, line }] of tables.entries()) {
    const location = `${schemaSqlPath}:${line}`
    for (const timestamp of ['created_at', 'updated_at']) {
      const column = columns.get(timestamp)
      if (column && !sqlTimestampColumn.test(column.definition)) {
        context.addError(`${schemaSqlPath}:${column.line}: ${table}.${timestamp} must be timestamptz(3) not null default current_timestamp`)
      }
    }
    if (!columns.has('created_at')) {
      context.addError(`${location}: table ${table} must have created_at`)
    }
    const updates = updatesByTable.get(table) ?? []
    if (columns.has('updated_at') && updates.length === 0) {
      context.addError(`${location}: table ${table} is never updated in place, so it must not have updated_at`)
    }
    for (const update of updates) {
      if (!columns.has('updated_at')) {
        context.addError(`${update.location}: updates ${table} in place, so ${table} must have updated_at`)
      } else if (!setsUpdatedAt(update.text)) {
        context.addError(`${update.location}: update of ${table} must set updated_at`)
      }
    }

    if (!cjkText.test(tableComments.get(table) ?? '')) {
      context.addError(`${location}: table ${table} needs a Chinese comment`)
    }
    for (const [name, column] of columns.entries()) {
      const comment = columnComments.get(`${table}.${name}`) ?? ''
      if (!cjkText.test(comment)) {
        context.addError(`${schemaSqlPath}:${column.line}: column ${table}.${name} needs a Chinese comment`)
      }
      const withoutForeignKey = comment.startsWith('无外键：')
      if (name.endsWith('_id') && !foreignKeyColumns.has(`${table}.${name}`) && !withoutForeignKey) {
        context.addError(`${schemaSqlPath}:${column.line}: reference ${table}.${name} needs a foreign key or a '无外键：' reason`)
      }
      if (withoutForeignKey && foreignKeyColumns.has(`${table}.${name}`)) {
        context.addError(`${schemaSqlPath}:${column.line}: ${table}.${name} has a foreign key but its comment says 无外键`)
      }
    }
  }
}
