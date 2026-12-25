import { lineNumberAt } from './repository.mjs'

export const schemaSqlPath = 'server/schema/src/main/resources/db/migration/V1__schema.sql'

export function normalizeSqlType(type) {
  return type
    .replace(/\s+/gu, ' ')
    .replace(/\s*([(),])\s*/gu, '$1')
    .trim()
    .toLowerCase()
}

const sqlColumnTypeEnd =
  /\s(?:not null|null|default|primary key|references|generated|check|unique|constraint|collate)\b/u
const sqlForeignKeyClause =
  /^(?:constraint [a-z_][a-z0-9_]* )?foreign key ?\(([^)]*)\) ?references ([a-z_][a-z0-9_]*) ?(?:\(([^)]*)\))?(.*)$/u
const sqlInlineReference = /\breferences ([a-z_][a-z0-9_]*) ?(?:\(([^)]*)\))?(.*)$/u
const sqlOnDelete = /\bon delete (restrict|cascade|set null|set default|no action)\b/u

/** 拆分 `create table` / `alter table` 主体中的顶层条目，去掉行注释并保留起始行号。 */
function splitSqlItems(source, bodyStart, bodyEnd) {
  const items = []
  let text = ''
  let itemStart = bodyStart
  let depth = 0
  const flush = () => {
    const normalized = text.replace(/\s+/gu, ' ').trim().toLowerCase()
    if (normalized) {
      const leading = source.slice(itemStart).search(/[^\s,]/u)
      items.push({ text: normalized, line: lineNumberAt(source, itemStart + Math.max(leading, 0)) })
    }
    text = ''
  }
  for (let index = bodyStart; index < bodyEnd; index++) {
    if (source.startsWith('--', index)) {
      const lineEnd = source.indexOf('\n', index)
      index = (lineEnd < 0 || lineEnd > bodyEnd ? bodyEnd : lineEnd) - 1
      continue
    }
    const ch = source[index]
    if (ch === '(') {
      depth += 1
    } else if (ch === ')') {
      depth -= 1
    }
    if (ch === ',' && depth === 0) {
      flush()
      itemStart = index + 1
    } else {
      text += ch
    }
  }
  flush()
  return items
}

function sqlForeignKey(table, columns, refTable, refColumns, tail, line) {
  return {
    table,
    columns: columns.split(',').map((column) => column.trim()),
    refTable,
    refColumns: refColumns ? refColumns.split(',').map((column) => column.trim()) : [],
    onDelete: tail.match(sqlOnDelete)?.[1] ?? null,
    line,
  }
}

function unescapeSqlString(text) {
  return text.replace(/''/gu, "'")
}

/** V1 基线的表、列（声明顺序）、外键与注释。 */
export function schemaModel(context) {
  if (!context.cache.has('schemaModel')) {
    context.cache.set('schemaModel', parseSchemaModel(context.read(schemaSqlPath)))
  }
  return context.cache.get('schemaModel')
}

function parseSchemaModel(source) {
  const tables = new Map()
  const foreignKeys = []
  for (const match of source.matchAll(/create\s+table\s+([a-z_][a-z0-9_]*)\s*\(([\s\S]*?)\n\);/giu)) {
    const table = match[1].toLowerCase()
    const columns = new Map()
    const bodyStart = match.index + match[0].indexOf('(') + 1
    for (const item of splitSqlItems(source, bodyStart, bodyStart + match[2].length + 1)) {
      const foreignKey = item.text.match(sqlForeignKeyClause)
      if (foreignKey) {
        foreignKeys.push(sqlForeignKey(table, foreignKey[1], foreignKey[2], foreignKey[3], foreignKey[4], item.line))
        continue
      }
      const head = item.text.match(/^"?([a-z_][a-z0-9_]*)"? (.*)$/u)
      if (!head || ['constraint', 'primary', 'unique', 'check', 'foreign', 'exclude'].includes(head[1])) {
        continue
      }
      const typeEnd = head[2].search(sqlColumnTypeEnd)
      columns.set(head[1], {
        type: normalizeSqlType(typeEnd < 0 ? head[2] : head[2].slice(0, typeEnd)),
        definition: head[2],
        line: item.line,
      })
      const inline = head[2].match(sqlInlineReference)
      if (inline) {
        foreignKeys.push(sqlForeignKey(table, head[1], inline[1], inline[2], inline[3], item.line))
      }
    }
    tables.set(table, { columns, line: lineNumberAt(source, match.index) })
  }
  for (const match of source.matchAll(/alter\s+table\s+([a-z_][a-z0-9_]*)\s([\s\S]*?);/giu)) {
    const bodyStart = match.index + match[0].length - match[2].length - 1
    for (const item of splitSqlItems(source, bodyStart, bodyStart + match[2].length)) {
      const foreignKey = item.text.replace(/^add /u, '').match(sqlForeignKeyClause)
      if (foreignKey) {
        foreignKeys.push(
          sqlForeignKey(match[1].toLowerCase(), foreignKey[1], foreignKey[2], foreignKey[3], foreignKey[4], item.line),
        )
      }
    }
  }
  const tableComments = new Map()
  for (const match of source.matchAll(/comment\s+on\s+table\s+([a-z_][a-z0-9_]*)\s+is\s+'((?:[^']|'')*)'/giu)) {
    tableComments.set(match[1].toLowerCase(), unescapeSqlString(match[2]))
  }
  const columnComments = new Map()
  for (const match of source.matchAll(
    /comment\s+on\s+column\s+([a-z_][a-z0-9_]*)\.([a-z_][a-z0-9_]*)\s+is\s+'((?:[^']|'')*)'/giu,
  )) {
    columnComments.set(`${match[1].toLowerCase()}.${match[2].toLowerCase()}`, unescapeSqlString(match[3]))
  }
  return { source, tables, foreignKeys, tableComments, columnComments }
}
