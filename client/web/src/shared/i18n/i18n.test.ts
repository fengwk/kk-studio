import { CHAT_SPACE_SCHEDULE_RUN_RESULT_VALUES, CONFIG_SYNC_KIND_VALUES, EXECUTION_EXIT_KIND_VALUES, type JobStatus } from '@/shared/api/generated/contracts'
import { LOCALIZED_TOOL_VERBS } from '@/shared/i18n/tool-verbs'
import { readFileSync, readdirSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { act, renderHook } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import {
  getLocale,
  LOCALE_STORAGE_KEY,
  setLocale,
  translate,
  useI18n,
} from '@/shared/i18n'
import { SYSTEM_SECTION_LABELS } from '@/shared/lib/system-section-labels'
import { messageCatalog } from '@/shared/i18n/catalogs'

it('gives each merged message exactly one source catalog', () => {
  const modules = import.meta.glob<Record<string, object>>(['./catalogs/*.ts', '!./catalogs/index.ts'], { eager: true })
  const sources = new Map<string, string[]>()
  for (const [path, exports] of Object.entries(modules)) {
    for (const [name, catalog] of Object.entries(exports)) {
      if (!name.endsWith('Catalog')) continue
      for (const key of Object.keys(catalog)) {
        sources.set(key, [...(sources.get(key) ?? []), `${path}:${name}`])
      }
    }
  }
  expect([...sources.keys()].sort()).toEqual(Object.keys(messageCatalog).sort())
  expect([...sources].filter(([, paths]) => paths.length > 1)).toEqual([])
})

describe('i18n runtime', () => {
  function storageChanged(key: string | null, storageArea = localStorage) {
    act(() => {
      window.dispatchEvent(new StorageEvent('storage', { key, storageArea }))
    })
  }

  it.each(['remove', 'clear', 'invalid'])('defaults to en-US after cross-tab %s', (change) => {
    if (change === 'remove') localStorage.removeItem(LOCALE_STORAGE_KEY)
    if (change === 'clear') localStorage.clear()
    if (change === 'invalid') localStorage.setItem(LOCALE_STORAGE_KEY, 'fr-FR')
    storageChanged(change === 'clear' ? null : LOCALE_STORAGE_KEY)
    expect(getLocale()).toBe('en-US')
    expect(document.documentElement.lang).toBe('en-US')
    expect(localStorage.getItem(LOCALE_STORAGE_KEY)).toBe(change === 'invalid' ? 'fr-FR' : null)
  })

  it('only synchronizes another tab’s preference on a matching local storage event', () => {
    const { result } = renderHook(useI18n)
    localStorage.setItem(LOCALE_STORAGE_KEY, 'en-US')
    storageChanged('other')
    storageChanged(LOCALE_STORAGE_KEY, sessionStorage)
    expect(translate('settings.sections.environments')).toBe('环境')
    expect(result.current.locale).toBe('zh-CN')
    storageChanged(LOCALE_STORAGE_KEY)
    expect(result.current.locale).toBe('en-US')
    expect(document.documentElement.lang).toBe('en-US')
  })

  it('keeps the page selection when storage rejects writes', () => {
    setLocale('en-US')
    const write = vi.spyOn(Storage.prototype, 'setItem').mockImplementationOnce(() => {
      throw new DOMException('Full', 'QuotaExceededError')
    })
    try {
      const { result, rerender } = renderHook(useI18n)
      act(() => setLocale('zh-CN'))
      rerender()
      expect(write).toHaveBeenCalledWith(LOCALE_STORAGE_KEY, 'zh-CN')
      expect(localStorage.getItem(LOCALE_STORAGE_KEY)).toBe('en-US')
      expect(translate('settings.sections.environments')).toBe('环境')
      expect(result.current.t('settings.sections.environments')).toBe('环境')
      expect(document.documentElement.lang).toBe('zh-CN')
    } finally {
      write.mockRestore()
    }
  })

  it('persists locale changes and synchronizes document.lang', () => {
    setLocale('zh-CN')
    expect(localStorage.getItem(LOCALE_STORAGE_KEY)).toBe('zh-CN')
    expect(document.documentElement.lang).toBe('zh-CN')

    setLocale('en-US')
    expect(localStorage.getItem(LOCALE_STORAGE_KEY)).toBe('en-US')
    expect(document.documentElement.lang).toBe('en-US')
  })

  it('rerenders hook consumers when the locale changes', () => {
    const { result } = renderHook(() => useI18n())

    expect(result.current.locale).toBe('zh-CN')
    expect(result.current.t('settings.sections.environments')).toBe('环境')

    const previous = result.current.t
    act(() => {
      result.current.setLocale('en-US')
    })

    expect(result.current.locale).toBe('en-US')
    expect(result.current.t('settings.sections.environments')).toBe('Environments')
    expect(previous('settings.sections.environments')).toBe('环境')
  })

  it.each([
    ['en-US', 'A model or model group with this name already exists. Choose another name.', /default YOLO|skill loading/i],
    ['zh-CN', '已存在同名模型或模型组，请换一个名称', /默认 YOLO|技能加载/u],
  ] as const)('uses the current settings and resource copy in %s', (locale, duplicateModel, retiredSettings) => {
    setLocale(locale)
    const confirmation = translate('plugins.disconnectConfirm', { name: 'Example Plugin' })
    expect(confirmation).toContain('Example Plugin')
    expect(confirmation).not.toContain('{name}')
    expect(translate('ai.catalog.validation.duplicateModel')).toBe(duplicateModel)
    expect(translate('settings.section.tool.description')).not.toMatch(retiredSettings)
    expect(translate('settings.section.tool.gateway.title')).not.toMatch(retiredSettings)
  })

  it('returns a visible deterministic marker for missing messages', () => {
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    const missingKey: string = 'missing.example'
    try {
      // 测试意图：未知 key 在编译期被拒绝，同时运行时仍保留缺失文案标记。
      // @ts-expect-error string 类型的动态 key 不得传入 translate。
      expect(translate(missingKey)).toBe('⟦missing:missing.example⟧')
      expect(consoleError).toHaveBeenCalledWith('Missing i18n message: missing.example')
    } finally {
      consoleError.mockRestore()
    }
  })
})

/**
 * 双语字典是同一份产品文案的两个 locale：任何 key 的 en-US / zh-CN 都必须同时存在，
 * 且插值占位符名称集合完全一致（数量与名字），避免译文丢占位符导致运行时渲染出
 * ⟦missing:name⟧ 或吞掉变量。
 */
describe('i18n catalog locale alignment', () => {
  const catalog = messageCatalog as Record<string, Record<string, string>>
  const locales = ['en-US', 'zh-CN'] as const
  const placeholderPattern = /\{\{\s*([\w.-]+)\s*\}\}/gu

  function placeholderNames(text: string): string[] {
    return [...text.matchAll(placeholderPattern)].map((match) => match[1]!).sort()
  }

  it('defines a non-empty message for both locales under every key', () => {
    for (const [key, messages] of Object.entries(catalog)) {
      for (const locale of locales) {
        const message = messages[locale]
        expect(typeof message, `${key} ${locale}`).toBe('string')
        expect(message.trim(), `${key} ${locale}`).not.toBe('')
      }
    }
  })

  it('keeps the same placeholder names in both locales', () => {
    for (const [key, messages] of Object.entries(catalog)) {
      expect(placeholderNames(messages['zh-CN']), key).toEqual(placeholderNames(messages['en-US']))
    }
  })

  it('describes current runtime and update progress without task phase states', () => {
    // 运行状态只表达当前快照与下载进度：无历史任务阶段，也不把 100% 下载写成更新成功。
    expect(catalog['ai.environment.runtime.unavailable']?.['zh-CN']).toContain('不可用')
    expect(catalog['ai.environment.update.none']?.['zh-CN']).toBe('无进行中的更新')
    expect(catalog['ai.environment.update.progressUnknownTotal']?.['zh-CN']).toContain(
      '总大小未知',
    )
    expect(
      Object.keys(catalog).filter((key) => key.startsWith('ai.environment.update.phase.')),
    ).toEqual([])
  })
})

// 有限值分别来自表单字段、协议枚举和界面状态；不得用前缀通配保留未使用文案。
const jobStatuses = ['RUNNING', 'STOPPING', 'COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'UNKNOWN'] as const satisfies readonly JobStatus[]
const dynamicKeys = new Set([
  ...Object.values(SYSTEM_SECTION_LABELS).map(value => `ai.context.${value}`),
  ...jobStatuses.map(value => `ai.runtime.job.status.${value}`),
  ...EXECUTION_EXIT_KIND_VALUES.map(value => `ai.runtime.unconfirmedExecutions.kind.${value}`),
  ...CHAT_SPACE_SCHEDULE_RUN_RESULT_VALUES.map(value => `chatSpace.scheduleResult.${value}`),
  ...['sourceMissing', 'sourceMoved', 'targetMissing', 'targetMoved', 'orderChanged', 'invalidDrop'].map(value => `chatSpace.drag.${value}`),
  ...['command', 'workdir', 'background', 'timeout_seconds', 'title'].map(value => `ai.runtime.shell.${value}`),
  ...LOCALIZED_TOOL_VERBS.map(value => `ai.runtime.tool.verb.${value}`),
  ...["basics", "limits", "pricing", "execution", "prompt", "capabilities"].map(value => `ai.catalog.section.${value}`),
  ...["1", "2", "3", "4", "5", "6", "7"].map(value => `ai.catalog.form.weekday.${value}`),
  ...['missingBounds', 'nonIntegerBounds', 'boundsTooLarge'].map(value => `ai.catalog.form.pricingRange.${value}`),
  ...["pricingOverlapTokens", "pricingDuplicateTier", "pricingOverlapTime"].map(value => `ai.catalog.form.${value}`),
  ...["schedules"].map(value => `chatSpace.${value}`),
  ...CONFIG_SYNC_KIND_VALUES.map(value => `settings.sync.kind.${value}`),
  ...['READ', 'COLLABORATE', 'ORGANIZE', 'MANAGE_AGENT', 'MANAGE_SCHEDULE', 'MANAGE_RESOURCE', 'SHARE', 'DELETE']
    .map(value => `ai.catalog.permission.${value}`),
  ...["agents", "models", "providers"].map(value => `settings.sections.${value}`),
  ...["REACHABLE", "UNREACHABLE", "NOT_CHECKED", "INDETERMINATE"].map(value => `plugins.connectionCheck.reachability.${value}`),
  ...["ACCEPTED", "REJECTED", "UNAVAILABLE", "NOT_CHECKED"].map(value => `plugins.connectionCheck.authentication.${value}`),
  ...["format", "duplicate", "limit", "length"].map(value => `ai.environment.form.agentsPathError.${value}`),
  ...['includeTools', 'excludeTools', 'env', 'headers'].map(value => `ai.environment.mcp.${value}`),
  ...["CONNECTING", "READY", "DISCONNECTED", "UPDATE_FAILED"].map(value => `ai.environment.events.message.${value}`),
  ...["ide", "file", "exec", "localAgent", "available", "unavailable", "unknown"].map(value => `environment.capability.${value}`),
  ...["COMPLETED", "FAILED", "STOPPED", "CANCELLED"].map(value => `ai.runtime.agentTree.outcome.${value}`),
  ...["preparing", "queued", "running", "succeeded", "failed", "cancelled", "unknown"].map(value => `ai.runtime.tool.${value}`),
  ...["one", "other"].map(value => `ai.runtime.mutation.lossyDecode.write.${value}`),
  ...["one", "other"].map(value => `ai.runtime.mutation.lossyDecode.edit.${value}`),
])

const sourceRoot = resolve(process.cwd(), 'src')
const catalogDefinitionRoot = resolve(sourceRoot, 'shared/i18n/catalogs')

/** 拼接源码文本：目录模块本身是 key 定义处，不能算引用方。 */
function collectSourceText(dir: string): string {
  const chunks: string[] = []
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const fullPath = join(dir, entry.name)
    if (entry.isDirectory()) {
      if (fullPath !== catalogDefinitionRoot) {
        chunks.push(collectSourceText(fullPath))
      }
    } else if (/\.(?:ts|tsx)$/u.test(entry.name) && !/\.(?:test|spec)\./u.test(entry.name)) {
      chunks.push(readFileSync(fullPath, 'utf8'))
    }
  }
  return chunks.join('\n')
}

/**
 * 文案只用来说明界面事实：资源目录里的每个 key 都必须还有源码引用方，
 * 否则它是旧界面留下的废弃文案，只能靠全仓 grep 才能发现。
 */
describe('i18n catalog key usage', () => {
  it('references every catalog key from production source or a finite dynamic value', () => {
    const source = collectSourceText(sourceRoot)
    const references = new Set(Array.from(source.matchAll(/(['"`])([\w.-]+)\1/gu), ([, , key]) => key))
    const unreferenced = Object.keys(messageCatalog).filter(
      key => !references.has(key) && !dynamicKeys.has(key),
    )
    expect(unreferenced, 'catalog keys without a production source reference').toEqual([])
    for (const key of dynamicKeys) {
      expect(Object.hasOwn(messageCatalog, key), key).toBe(true)
    }
  })
})

describe('user-facing guidance', () => {
  // 仓库地址错误要列出服务端接受的全部格式；目录错误不写死 Daemon 版本号。
  it('states the accepted repository forms and names no Daemon version', () => {
    for (const locale of ['en-US', 'zh-CN'] as const) {
      setLocale(locale)
      const invalid = translate('skills.error.repositoryInvalid')
      for (const form of ['owner/repo', 'HTTPS', 'git@host:owner/repo', 'ssh://git@host/']) {
        expect(invalid).toContain(form)
      }
      expect(translate('chatSpace.directoryFailed')).not.toMatch(/\d+\.\d+/)
    }
  })
})
