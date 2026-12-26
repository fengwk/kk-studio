import { describe, expect, it } from 'vitest'
import { buildSchemaPlaceholder, parsePluginValuesSchema, validatePluginValues } from './plugin-schema'

describe('plugin-schema parser', () => {
  it('parses valid controlled schemas correctly', () => {
    const validJson = {
      type: 'object',
      description: 'Test plugin config',
      properties: {
        enabled: { type: 'boolean', description: 'Enable plugin' },
        retries: { type: 'integer', description: 'Retry count' },
        timeoutSeconds: { type: 'number', description: 'Timeout in seconds' },
        mode: {
          type: 'string',
          description: 'Execution mode',
          enum: ['FAST', 'THOROUGH'],
        },
        tags: {
          type: 'array',
          description: 'Tags list',
          items: { type: 'string' },
        },
        nested: {
          type: 'object',
          description: 'Nested settings',
          properties: {
            endpoint: { type: 'string' },
          },
          required: ['endpoint'],
          additionalProperties: false,
        },
      },
      required: ['enabled'],
      additionalProperties: false,
    }

    const result = parsePluginValuesSchema(validJson)
    expect(result.ok).toBe(true)
    if (result.ok) {
      expect(result.schema.description).toBe('Test plugin config')
      expect(result.schema.properties.enabled.kind).toBe('boolean')
      expect(result.schema.properties.mode.kind).toBe('string')
      if (result.schema.properties.mode.kind === 'string') {
        expect(result.schema.properties.mode.enum).toEqual(['FAST', 'THOROUGH'])
      }
      expect(result.schema.properties.nested.kind).toBe('object')
      expect(result.schema.required).toEqual(['enabled'])
    }
  })

  it('rejects unsupported schema keywords explicitly', () => {
    const withRef = {
      type: 'object',
      $ref: '#/definitions/MyType',
      properties: {},
      required: [],
      additionalProperties: false,
    }
    const resRef = parsePluginValuesSchema(withRef)
    expect(resRef.ok).toBe(false)
    if (!resRef.ok) {
      expect(resRef.error).toContain('Unsupported schema keyword "$ref"')
    }

    const withOneOf = {
      type: 'object',
      oneOf: [{ type: 'string' }],
      properties: {},
      required: [],
      additionalProperties: false,
    }
    const resOneOf = parsePluginValuesSchema(withOneOf)
    expect(resOneOf.ok).toBe(false)
    if (!resOneOf.ok) {
      expect(resOneOf.error).toContain('Unsupported schema keyword "oneOf"')
    }

    const withMin = {
      type: 'object',
      properties: {
        port: { type: 'integer', minimum: 1024 },
      },
      required: [],
      additionalProperties: false,
    }
    const resMin = parsePluginValuesSchema(withMin)
    expect(resMin.ok).toBe(false)
    if (!resMin.ok) {
      expect(resMin.error).toContain('Unsupported schema keyword "minimum"')
    }
  })

  it('rejects non-object roots', () => {
    expect(parsePluginValuesSchema(null).ok).toBe(false)
    expect(parsePluginValuesSchema(undefined).ok).toBe(false)
    expect(parsePluginValuesSchema('not an object').ok).toBe(false)
    expect(parsePluginValuesSchema('"type"').ok).toBe(false)
    expect(parsePluginValuesSchema(42).ok).toBe(false)
    expect(parsePluginValuesSchema([]).ok).toBe(false)
    expect(parsePluginValuesSchema({ type: 'string' }).ok).toBe(false)
  })

  it('strictly validates description, properties, required, enum, and additionalProperties', () => {
    const valid = {
      type: 'object',
      properties: { foo: { type: 'string' } },
      required: [],
      additionalProperties: false,
    }
    // 每个负例只改变一个边界，避免缺失的其它字段掩盖被测校验。
    for (const change of [
      { description: 12345 },
      { properties: undefined },
      { properties: 'invalid' },
      { required: undefined },
      { required: 'foo' },
      { required: [123] },
      { required: [''] },
      { required: ['  '] },
      { required: ['foo', 'foo'] },
      { required: ['bar'] },
      { required: ['constructor'] },
      { additionalProperties: undefined },
      { additionalProperties: 'yes' },
      { properties: { bad: null } },
      { properties: { bad: { type: 123 } } },
      { properties: { bad: { type: 'custom' } } },
      { properties: { list: { type: 'array' } } },
      { properties: { mode: { type: 'string', enum: [] } } },
      { properties: { mode: { type: 'string', enum: ['A', 'A'] } } },
      { properties: { mode: { type: 'string', enum: [''] } } },
      { properties: { mode: { type: 'string', enum: [' '] } } },
      { properties: { mode: { type: 'string', enum: [123] } } },
      { properties: { mode: { type: 'string', enum: 'A' } } },
      { properties: { nested: { type: 'object', properties: {}, additionalProperties: false } } },
    ]) {
      expect(parsePluginValuesSchema({ ...valid, ...change }).ok)
        .toBe(false)
    }
    const undeclared = parsePluginValuesSchema({ ...valid, required: ['bar'] })
    expect(undeclared.ok).toBe(false)
    if (!undeclared.ok) {
      expect(undeclared.error).toContain('not defined in properties')
    }
  })

  it('parses minLength on strings and enums and maxItems on arrays', () => {
    const result = parsePluginValuesSchema({
      type: 'object',
      properties: {
        name: { type: 'string', minLength: 2 },
        mode: { type: 'string', enum: ['FAST', 'THOROUGH'], minLength: 3 },
        tags: { type: 'array', maxItems: 3, items: { type: 'string', minLength: 1 } },
        emptyOk: { type: 'array', maxItems: 0, items: { type: 'string', minLength: 0 } },
      },
      required: [],
      additionalProperties: false,
    })
    expect(result.ok).toBe(true)
    if (!result.ok) return
    const { name, mode, tags, emptyOk } = result.schema.properties
    expect(name).toMatchObject({ kind: 'string', minLength: 2 })
    expect(mode).toMatchObject({ kind: 'string', enum: ['FAST', 'THOROUGH'], minLength: 3 })
    expect(tags).toMatchObject({ kind: 'array', maxItems: 3 })
    expect(emptyOk).toMatchObject({ kind: 'array', maxItems: 0 })
  })

  it('rejects invalid minLength and maxItems values and misplaced keywords like the backend codec', () => {
    const root = {
      type: 'object',
      properties: {} as Record<string, unknown>,
      required: [],
      additionalProperties: false,
    }
    for (const badValue of [-1, 1.5, '2', null, 2147483648]) {
      for (const element of [
        { type: 'string', minLength: badValue },
        { type: 'string', enum: ['AB'], minLength: badValue },
        { type: 'array', items: { type: 'string' }, maxItems: badValue },
      ]) {
        expect(parsePluginValuesSchema({ ...root, properties: { bad: element } }).ok).toBe(false)
      }
    }
    for (const misplaced of [
      { type: 'integer', minLength: 1 },
      { type: 'number', minLength: 1 },
      { type: 'boolean', minLength: 1 },
      { type: 'array', items: { type: 'string' }, minLength: 1 },
      { type: 'string', maxItems: 1 },
      { type: 'object', properties: {}, required: [], additionalProperties: false, maxItems: 1 },
    ]) {
      expect(parsePluginValuesSchema({ ...root, properties: { bad: misplaced } }).ok).toBe(false)
    }
  })

  it('validates minLength by code points and maxItems recursively before submit', () => {
    const parsed = parsePluginValuesSchema({
      type: 'object',
      properties: {
        name: { type: 'string', minLength: 2 },
        tags: { type: 'array', maxItems: 2, items: { type: 'string', minLength: 2 } },
        nested: {
          type: 'object',
          properties: { code: { type: 'string', minLength: 3 } },
          required: [],
          additionalProperties: false,
        },
      },
      required: [],
      additionalProperties: false,
    })
    if (!parsed.ok) throw new Error(parsed.error)
    const schema = parsed.schema

    // 单个 emoji 占两个 UTF-16 code unit，但只有一个 Unicode code point。
    expect(validatePluginValues(schema, { name: '😀' })).toEqual({
      path: '$.name',
      rule: 'minLength',
      limit: 2,
    })
    expect(validatePluginValues(schema, { name: '😀a', tags: ['ok', 'go'], nested: { code: 'abc' } })).toBeNull()
    expect(validatePluginValues(schema, { name: 'ab', tags: ['ok', 'go', 'no'] })).toEqual({
      path: '$.tags',
      rule: 'maxItems',
      limit: 2,
    })
    expect(validatePluginValues(schema, { name: 'ab', tags: ['ok', 'x'] })).toEqual({
      path: '$.tags[1]',
      rule: 'minLength',
      limit: 2,
    })
    expect(validatePluginValues(schema, { name: 'ab', nested: { code: 'ab' } })).toEqual({
      path: '$.nested.code',
      rule: 'minLength',
      limit: 3,
    })
  })

  it('accepts null descriptions and declared special names without prototype inheritance', () => {
    const result = parsePluginValuesSchema(
      JSON.parse(
        '{"type":"object","description":null,"properties":{"__proto__":{"type":"string"},'
          + '"constructor":{"type":"number"}},"required":["constructor"],"additionalProperties":true}',
      ),
    )
    expect(result.ok).toBe(true)
    if (result.ok) {
      expect(result.schema.description).toBeUndefined()
      expect(Object.hasOwn(result.schema.properties, '__proto__')).toBe(true)
      expect(result.schema.properties.constructor).toEqual({ kind: 'number', description: undefined })
      expect(result.schema.additionalProperties).toBe(true)
    }
  })
})

describe('buildSchemaPlaceholder', () => {
  function elementOf(properties: unknown, required: string[] = []) {
    const parsed = parsePluginValuesSchema({
      type: 'object',
      properties,
      required,
      additionalProperties: false,
    } as Record<string, unknown>)
    if (!parsed.ok) {
      throw new Error(parsed.error)
    }
    return parsed.schema.properties
  }

  it('builds only type placeholders and never invents plugin defaults', () => {
    const props = elementOf({
      text: { type: 'string' },
      mode: { type: 'string', enum: ['FAST', 'THOROUGH'] },
      count: { type: 'integer' },
      ratio: { type: 'number' },
      flag: { type: 'boolean' },
      list: { type: 'array', items: { type: 'string' } },
    })

    expect(buildSchemaPlaceholder(props.text)).toBe('')
    // 枚举不预选任何候选，否则等于发明插件默认值。
    expect(buildSchemaPlaceholder(props.mode)).toBe('')
    expect(buildSchemaPlaceholder(props.count)).toBe(0)
    expect(buildSchemaPlaceholder(props.ratio)).toBe(0)
    expect(buildSchemaPlaceholder(props.flag)).toBe(false)
    expect(buildSchemaPlaceholder(props.list)).toEqual([])
  })

  it('omits optional properties so an anonymous single output never gains a null or empty name', () => {
    const props = elementOf(
      {
        name: { type: 'string' },
        kind: { type: 'string', enum: ['IMAGE', 'VIDEO'] },
        nodeId: { type: 'string' },
        index: { type: 'integer' },
        limit: { type: 'object', properties: { max: { type: 'integer' } }, required: ['max'], additionalProperties: false },
      },
      ['kind', 'nodeId', 'index'],
    )

    const placeholder = buildSchemaPlaceholder(props.limit) as Record<string, unknown>
    expect(placeholder).toHaveProperty('max')
    expect(Object.keys(placeholder)).toEqual(['max'])
  })

  it('keeps own keys for prototype-shaped property names', () => {
    // 用原始 JSON 文本声明属性名：对象字面量里的 __proto__ 只会改写原型，构造不出该用例。
    const parsed = parsePluginValuesSchema(
      JSON.parse(
        '{"type":"object","properties":{"item":{"type":"object","properties":' +
          '{"__proto__":{"type":"string"},"constructor":{"type":"string"}},' +
          '"required":["__proto__","constructor"],"additionalProperties":false}},' +
          '"required":["item"],"additionalProperties":false}',
      ),
    )
    if (!parsed.ok) {
      throw new Error(parsed.error)
    }
    const placeholder = buildSchemaPlaceholder(parsed.schema.properties.item) as Record<
      string,
      unknown
    >
    expect(Object.keys(placeholder)).toEqual(['__proto__', 'constructor'])
    expect(Object.getPrototypeOf(placeholder)).toBe(Object.prototype)
    expect(JSON.stringify(placeholder)).toBe('{"__proto__":"","constructor":""}')
  })
})
