import { resolve } from 'node:path'
import ts from 'typescript'
import { describe, expect, it } from 'vitest'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import {
  assembleSettingsUpdate,
  draftLeafPaths,
  settingsSectionsToDraft,
} from '@/features/settings/system-settings-draft'
import { validateSystemSettingsSchema } from '@/features/settings/system-settings-schema-validation'
import paths from './system-settings-paths.test.json'

describe('settings backend field contract', () => {
  // 对照后端字段事实，确保前端 DTO、草稿和 mock 与后端定义严格一致。
  it('matches every section DTO on both loading and submission', () => {
    const dto = makeSettingsDto()
    const draft = settingsSectionsToDraft(dto)
    const update = assembleSettingsUpdate(draft, dto.version)
    // 生成契约由后端 wire 门禁校验。分别解析读、写类型，不假设二者共用 section DTO。
    const file = resolve('src/shared/api/generated/contracts.ts')
    const program = ts.createProgram([file], { noLib: true, noResolve: true })
    const checker = program.getTypeChecker()
    const source = program.getSourceFile(file)!
    const symbols = checker.getExportsOfModule(checker.getSymbolAtLocation(source)!)
    function fields(type: string, metadata: string[]) {
      const dtoType = checker.getDeclaredTypeOfSymbol(symbols.find(symbol => symbol.name === type)!)
      return Object.fromEntries(dtoType.getProperties().filter(section => !metadata.includes(section.name)).map(section => [
        section.name, checker.getTypeOfSymbolAtLocation(section, source).getProperties().map(field => field.name).sort(),
      ]))
    }
    const read = fields('SystemSettingsDTO', ['version', 'createdAt', 'updatedAt'])
    const write = fields('SystemSettingsUpdateDTO', ['expectedVersion'])
    expect(Object.keys(draft).sort()).toEqual(Object.keys(read).sort())
    expect(write).toEqual(read)
    expect(Object.entries(read).flatMap(([section, fields]) => fields.map(field => `${section}.${field}`)).sort()).toEqual(paths)
    for (const section of Object.keys(draft) as (keyof typeof draft)[]) {
      expect(Object.keys(dto[section]).sort(), section).toEqual(read[section])
      expect(Object.keys(update[section]).sort(), section).toEqual(write[section])
    }
  })

  // 服务端 schema 路径必须与前端 mock 和运行时草稿分别一致，不能只让 mock 自洽。
  it('matches the server schema field paths without weakening validation', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const fixturePaths = schema.sections.flatMap((section) =>
      section.groups.flatMap((group) => group.fields.map((field) => field.path)),
    ).sort()
    expect(paths.length).toBeGreaterThan(0)
    expect(fixturePaths).toEqual(paths)
    expect(draftLeafPaths(draft).sort()).toEqual(paths)
    expect(validateSystemSettingsSchema(schema, draft)).toBeNull()
  })
})
