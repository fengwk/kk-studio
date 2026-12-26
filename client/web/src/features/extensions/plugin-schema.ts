export type PluginSchemaElement =
  | {
      kind: 'string'
      description?: string
      enum?: readonly string[]
      minLength?: number
    }
  | {
      kind: 'integer'
      description?: string
    }
  | {
      kind: 'number'
      description?: string
    }
  | {
      kind: 'boolean'
      description?: string
    }
  | {
      kind: 'array'
      description?: string
      items: PluginSchemaElement
      maxItems?: number
    }
  | {
      kind: 'object'
      description?: string
      properties: Record<string, PluginSchemaElement>
      required: readonly string[]
      additionalProperties: boolean
    }

interface PluginRootSchema {
  description?: string
  properties: Record<string, PluginSchemaElement>
  required: readonly string[]
  additionalProperties: boolean
}

export type ParseSchemaResult =
  | {
      ok: true
      schema: PluginRootSchema
    }
  | {
      ok: false
      error: string
    }

const ALLOWED_OBJECT_KEYS = new Set([
  'type',
  'description',
  'properties',
  'required',
  'additionalProperties',
])

const ALLOWED_STRING_KEYS = new Set(['type', 'description', 'enum', 'minLength'])
const ALLOWED_SCALAR_KEYS = new Set(['type', 'description'])
const ALLOWED_ARRAY_KEYS = new Set(['type', 'description', 'items', 'maxItems'])

/** 与 SchemaJsonCodec.optionalNonNegativeInt 一致：32 位非负整数，显式 null 也拒绝。 */
function optionalNonNegativeInt(
  record: Record<string, unknown>,
  key: 'minLength' | 'maxItems',
  path: string,
): number | undefined {
  if (!Object.hasOwn(record, key)) {
    return undefined
  }
  const value = record[key]
  if (
    typeof value !== 'number'
    || !Number.isInteger(value)
    || value < 0
    || value > 2147483647
  ) {
    throw new Error(`"${key}" at ${path} must be a non-negative integer`)
  }
  return value
}

function checkUnknownKeys(
  record: Record<string, unknown>,
  allowed: Set<string>,
  path: string,
): void {
  for (const key of Object.keys(record)) {
    if (!allowed.has(key)) {
      throw new Error(`Unsupported schema keyword "${key}" at ${path}`)
    }
  }
}

function parseElement(raw: unknown, path: string): PluginSchemaElement {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    throw new Error(`Schema at ${path} must be an object`)
  }
  const record = raw as Record<string, unknown>
  const type = record.type
  if (typeof type !== 'string') {
    throw new Error(`Schema at ${path} must have a string "type"`)
  }

  // description 错型时严禁静默忽略
  let description: string | undefined
  if ('description' in record && record.description !== null) {
    if (typeof record.description !== 'string') {
      throw new Error(`"description" at ${path} must be a string`)
    }
    description = record.description
  }

  switch (type) {
    case 'string': {
      checkUnknownKeys(record, ALLOWED_STRING_KEYS, path)

      let enumValues: string[] | undefined
      if ('enum' in record) {
        if (!Array.isArray(record.enum)) {
          throw new Error(`"enum" at ${path} must be an array of strings`)
        }
        if (record.enum.length === 0) {
          throw new Error(`"enum" at ${path} must not be empty`)
        }
        const seen = new Set<string>()
        for (let i = 0; i < record.enum.length; i++) {
          const item = record.enum[i]
          if (typeof item !== 'string' || item.trim().length === 0) {
            throw new Error(`"enum" item at ${path}[${i}] must be a non-blank string`)
          }
          if (seen.has(item)) {
            throw new Error(`Duplicate enum value "${item}" at ${path}`)
          }
          seen.add(item)
        }
        enumValues = record.enum
      }
      const minLength = optionalNonNegativeInt(record, 'minLength', path)
      return { kind: 'string', description, enum: enumValues, minLength }
    }
    case 'integer': {
      checkUnknownKeys(record, ALLOWED_SCALAR_KEYS, path)
      return { kind: 'integer', description }
    }
    case 'number': {
      checkUnknownKeys(record, ALLOWED_SCALAR_KEYS, path)
      return { kind: 'number', description }
    }
    case 'boolean': {
      checkUnknownKeys(record, ALLOWED_SCALAR_KEYS, path)
      return { kind: 'boolean', description }
    }
    case 'array': {
      checkUnknownKeys(record, ALLOWED_ARRAY_KEYS, path)
      if (!('items' in record)) {
        throw new Error(`Array schema at ${path} must declare "items"`)
      }
      const items = parseElement(record.items, `${path}.items`)
      const maxItems = optionalNonNegativeInt(record, 'maxItems', path)
      return { kind: 'array', description, items, maxItems }
    }
    case 'object': {
      checkUnknownKeys(record, ALLOWED_OBJECT_KEYS, path)

      if (!('properties' in record)) {
        throw new Error(`"properties" at ${path} is required`)
      }
      if (
        !record.properties ||
        typeof record.properties !== 'object' ||
        Array.isArray(record.properties)
      ) {
        throw new Error(`"properties" at ${path} must be an object`)
      }

      // 使用 Object.fromEntries 避免原型污染并保留合法字段名
      const entries: [string, PluginSchemaElement][] = []
      for (const [key, propVal] of Object.entries(
        record.properties as Record<string, unknown>,
      )) {
        entries.push([key, parseElement(propVal, `${path}.properties.${key}`)])
      }
      const properties: Record<string, PluginSchemaElement> = Object.fromEntries(entries)

      if (!Object.hasOwn(record, 'required')) {
        throw new Error(`"required" at ${path} is required`)
      }
      const required: string[] = []
      if (!Array.isArray(record.required)) {
        throw new Error(`"required" at ${path} must be an array of strings`)
      }
      const seenReq = new Set<string>()
      for (let i = 0; i < record.required.length; i++) {
        const reqName = record.required[i]
        if (typeof reqName !== 'string' || reqName.trim().length === 0) {
          throw new Error(`"required" item at ${path}[${i}] must be a non-blank string`)
        }
        if (seenReq.has(reqName)) {
          throw new Error(`Duplicate required property "${reqName}" at ${path}`)
        }
        if (!Object.hasOwn(properties, reqName)) {
          throw new Error(
            `Required property "${reqName}" at ${path} is not defined in properties`,
          )
        }
        seenReq.add(reqName)
        required.push(reqName)
      }

      if (typeof record.additionalProperties !== 'boolean') {
        throw new Error(`"additionalProperties" at ${path} must be a boolean`)
      }
      const additionalProperties = record.additionalProperties

      return {
        kind: 'object',
        description,
        properties,
        required,
        additionalProperties,
      }
    }
    default:
      throw new Error(`Unsupported schema type "${String(type)}" at ${path}`)
  }
}

interface PluginValueConstraintViolation {
  path: string
  rule: 'minLength' | 'maxItems'
  limit: number
}

/**
 * 提交前校验普通值中的 minLength 与 maxItems：字符串按 Unicode code point 计长（同 Java codePointCount），
 * 数组按元素个数计上限并递归校验子项。返回第一条违规约束，合法时返回 null。
 */
export function validatePluginValues(
  schema: PluginRootSchema,
  values: Record<string, unknown>,
): PluginValueConstraintViolation | null {
  for (const [key, element] of Object.entries(schema.properties)) {
    if (Object.hasOwn(values, key)) {
      const error = validateElementConstraints(element, values[key], `$.${key}`)
      if (error !== null) {
        return error
      }
    }
  }
  return null
}

/** 只校验已提供值的 minLength / maxItems（规则同 InputValidator），缺失默认值由服务端补齐后判定。 */
function validateElementConstraints(
  element: PluginSchemaElement,
  value: unknown,
  path: string,
): PluginValueConstraintViolation | null {
  switch (element.kind) {
    case 'string': {
      if (typeof value !== 'string' || element.minLength === undefined) {
        return null
      }
      return Array.from(value).length < element.minLength
        ? { path, rule: 'minLength', limit: element.minLength }
        : null
    }
    case 'array': {
      if (!Array.isArray(value)) {
        return null
      }
      if (element.maxItems !== undefined && value.length > element.maxItems) {
        return { path, rule: 'maxItems', limit: element.maxItems }
      }
      for (let index = 0; index < value.length; index++) {
        const itemError = validateElementConstraints(element.items, value[index], `${path}[${index}]`)
        if (itemError !== null) {
          return itemError
        }
      }
      return null
    }
    case 'object': {
      if (value === null || typeof value !== 'object' || Array.isArray(value)) {
        return null
      }
      const record = value as Record<string, unknown>
      for (const [key, child] of Object.entries(element.properties)) {
        if (Object.hasOwn(record, key)) {
          const childError = validateElementConstraints(child, record[key], `${path}.${key}`)
          if (childError !== null) {
            return childError
          }
        }
      }
      return null
    }
    default:
      return null
  }
}

/**
 * 按 schema 构建新数组条目的待填写基础结构。
 *
 * <p>只给出类型占位（string 为空串、数字为 0、布尔为 false、数组为空数组），绝不发明插件默认值；optional 属性整体省略，
 * 因此新增的单输出条目不会把可选的 {@code name} 写成 null 或空串。枚举字段同样不预选任何候选。
 */
export function buildSchemaPlaceholder(element: PluginSchemaElement): unknown {
  switch (element.kind) {
    case 'string':
      return ''
    case 'integer':
    case 'number':
      return 0
    case 'boolean':
      return false
    case 'array':
      return []
    case 'object':
      return Object.fromEntries(
        element.required.map((name) => [name, buildSchemaPlaceholder(element.properties[name]!)]),
      )
  }
}

/**
 * 解析受控配置 valuesSchema 对象；严格 JSON 语法与重复键已由服务端 schema 编码保证。
 */
export function parsePluginValuesSchema(schemaJson: unknown): ParseSchemaResult {
  if (schemaJson === null || typeof schemaJson !== 'object' || Array.isArray(schemaJson)) {
    return { ok: false, error: 'valuesSchema must be an object' }
  }

  try {
    const root = parseElement(schemaJson, 'root')
    if (root.kind !== 'object') {
      return { ok: false, error: 'Root schema must be of type "object"' }
    }
    return {
      ok: true,
      schema: {
        description: root.description,
        properties: root.properties,
        required: root.required,
        additionalProperties: root.additionalProperties,
      },
    }
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : String(err),
    }
  }
}
