import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import type { JSONReport, JSONReportSpec, JSONReportSuite } from '@playwright/test/reporter'
import { describe, expect, it } from 'vitest'
import { resolveBrowserPort } from './browser-test-config'
import playwrightConfig from './playwright.config'

/** 单个子进程的上限。启动子进程的测试使用更大的外层上限，机器繁忙时由子进程上限先给出明确的失败。 */
const CHILD_TIMEOUT_MS = 10_000
const startsChild = { timeout: 2 * CHILD_TIMEOUT_MS }

/** 设置/清除 KK_BROWSER_PORT；port 为 undefined 表示变量缺失。 */
function applyBrowserPort(port: string | undefined) {
  if (port === undefined) {
    delete process.env.KK_BROWSER_PORT
  } else {
    process.env.KK_BROWSER_PORT = port
  }
}

/** 子进程环境变量隔离。 */
function childEnv(port: string | undefined) {
  const env = { ...process.env }
  if (port === undefined) {
    delete env.KK_BROWSER_PORT
  } else {
    env.KK_BROWSER_PORT = port
  }
  return env
}

/** 在 Node 子进程通过 loadConfigFromFile 读取 vite.browser.config 的配置，避免 jsdom realm 限制。 */
function loadViteBrowserConfig(port: string | undefined) {
  const script = `
    import { loadConfigFromFile } from 'vite';
    import path from 'node:path';
    const loaded = await loadConfigFromFile({ command: 'build', mode: 'production' }, path.resolve('vite.browser.config.ts'));
    const config = loaded?.config ?? {};
    console.log(JSON.stringify({
      appType: config.appType,
      outDir: config.build?.outDir,
      emptyOutDir: config.build?.emptyOutDir,
      inputs: config.build?.rollupOptions?.input,
      preview: config.preview,
      server: config.server,
    }));
  `
  const stdout = execFileSync(process.execPath, ['--input-type=module', '-e', script], {
    cwd: __dirname,
    encoding: 'utf8',
    timeout: CHILD_TIMEOUT_MS,
    env: childEnv(port),
  })
  return JSON.parse(stdout)
}

describe('playwright projects inventory', () => {
  const expectedProjects = [
    'layout',
    'pane',
    'install',
    'plugin',
    'composer-editor',
    'compaction',
    'subagent-tree',
    'mutation-review',
    'account-settings',
    'tool-card',
  ]

  // 验证全部浏览器套件收敛为具名 project，无遗漏无重复
  it('registers all required projects without duplicates or omissions', () => {
    const projectNames = playwrightConfig.projects?.map((p) => p.name) ?? []
    expect(projectNames).toEqual(expectedProjects)
    expect(new Set(projectNames).size).toBe(expectedProjects.length)
  })

  // 验证各 project 保留原有的输出目录、超时、截图与权限配置
  it('preserves suite-specific output directories, timeouts, and options', () => {
    const projects = playwrightConfig.projects ?? []
    const byName = Object.fromEntries(projects.map((p) => [p.name, p]))

    expect(byName.layout.outputDir).toBe('../../reports/layout')
    expect(byName.pane.outputDir).toBe('../../reports/pane')
    expect(byName.pane.timeout).toBe(60000)
    expect(byName.install.outputDir).toBe('../../reports/install-browser')
    expect(byName.install.use?.permissions).toEqual(['clipboard-read', 'clipboard-write'])
    expect(byName.plugin.outputDir).toBe('../../reports/browser/plugins')
    expect(byName.plugin.use?.screenshot).toBe('on')
    expect(byName['composer-editor'].outputDir).toBe('../../reports/composer-editor')
    expect(byName.compaction.outputDir).toBe('../../reports/compaction')
    expect(byName['subagent-tree'].outputDir).toBe('../../reports/subagent-tree')
    expect(byName['tool-card'].outputDir).toBe('../../reports/tool-card')
    expect(byName['account-settings'].outputDir).toBe('../../reports/browser/account-settings')
    expect(byName['tool-card'].timeout).toBe(120000)
  })

  // 验证全局 webServer 配置与默认 URL
  it('configures unified preview webServer with fail-closed timeout and strict readiness', () => {
    expect(playwrightConfig.webServer).toEqual({
      command: 'npm run preview:browser',
      url: 'http://127.0.0.1:5174/browser-tests/chat-space-collaboration-harness.html',
      reuseExistingServer: false,
      timeout: 30000,
    })
  })
})

describe('browser test collection coverage and exclusivity', () => {
  function collectSpecs(suite: JSONReportSuite): JSONReportSpec[] {
    return [...suite.specs, ...(suite.suites ?? []).flatMap(collectSpecs)]
  }

  // 使用 Playwright 的实际收集结果，验证文件匹配和用例级标签过滤共同生效。
  it('covers every browser test file without running any collected case in multiple projects', startsChild, () => {
    const cli = createRequire(import.meta.url).resolve('@playwright/test/cli')
    const stdout = execFileSync(process.execPath, [cli, 'test', '--list', '--reporter=json'], {
      cwd: __dirname,
      encoding: 'utf8',
      timeout: CHILD_TIMEOUT_MS,
      env: childEnv(undefined),
    })
    const report: JSONReport = JSON.parse(stdout)
    const specs = report.suites.flatMap(collectSpecs)
    const browserTestsDir = path.resolve(__dirname, 'browser-tests')
    const allTestFiles = fs
      .readdirSync(browserTestsDir)
      .filter((file) => file.endsWith('.pw.ts') || file.endsWith('.browser.ts'))
      .sort()

    // A case declared by a shared helper can have a different source file than its suite.
    expect(report.suites.map((suite) => suite.file).sort()).toEqual(allTestFiles)
    expect(allTestFiles).toContain('shared-ui-visual.pw.ts')
    expect(allTestFiles).toContain('canvas-editor.pw.ts')
    expect(allTestFiles).toContain('resource-attachment-ide.pw.ts')
    expect(allTestFiles).toContain('custom-message-queue.pw.ts')
    expect(allTestFiles).toContain('viz.pw.ts')
    expect(allTestFiles).toContain('questionnaire-card.pw.ts')
    expect(allTestFiles).toContain('ide-views-inventory.pw.ts')

    const projectsFor = (cases: JSONReportSpec[]) => [...new Set(
      cases.flatMap((spec) => spec.tests.map((test) => test.projectName)),
    )].sort()
    expect(projectsFor(specs)).toEqual((playwrightConfig.projects ?? []).map((p) => p.name).sort())

    for (const spec of specs) {
      expect(spec.tests, `${spec.file}: ${spec.title}`).toHaveLength(1)
    }
    const layoutFiles = ['custom-message-queue.pw.ts', 'viz.pw.ts', 'ide-views-inventory.pw.ts', 'footer-context.pw.ts']
    for (const file of allTestFiles) {
      const cases = report.suites.filter((suite) => suite.file === file).flatMap(collectSpecs)
      if (file === 'ide-pane.pw.ts') {
        const isChatSpacePane = (spec: JSONReportSpec) => spec.tags.includes('chat-space-pane')
        expect(projectsFor(cases.filter(isChatSpacePane))).toEqual(['pane'])
        expect(projectsFor(cases.filter((spec) => !isChatSpacePane(spec)))).toEqual(['layout'])
      } else if (layoutFiles.includes(file)) {
        expect(projectsFor(cases), file).toEqual(['layout'])
      } else {
        expect(projectsFor(cases), file).toHaveLength(1)
      }
    }
  })
})

describe('browser port contract (KK_BROWSER_PORT)', () => {
  // 缺省时默认使用 5174
  it('defaults to 5174 when KK_BROWSER_PORT is undefined', () => {
    const previous = process.env.KK_BROWSER_PORT
    applyBrowserPort(undefined)
    try {
      expect(resolveBrowserPort()).toBe(5174)
    } finally {
      applyBrowserPort(previous)
    }
  })

  // 显式指定合法端口生效
  it('resolves valid decimal port string', () => {
    const previous = process.env.KK_BROWSER_PORT
    applyBrowserPort('5188')
    try {
      expect(resolveBrowserPort()).toBe(5188)
    } finally {
      applyBrowserPort(previous)
    }
  })

  // 显式传入非法值时受控抛错，绝不静默回退
  it('throws descriptive error on invalid port values without silent fallback', () => {
    const previous = process.env.KK_BROWSER_PORT
    try {
      for (const invalid of ['', 'http-5174', '5174 ', '0', '65536', 'abc', '-1']) {
        applyBrowserPort(invalid)
        expect(() => resolveBrowserPort()).toThrow(/KK_BROWSER_PORT/)
      }
    } finally {
      applyBrowserPort(previous)
    }
  })

  // 验证通过环境变量覆盖时，vite browser preview 端口与配置同步
  it('passes port override to vite browser config', startsChild, () => {
    const effective = loadViteBrowserConfig('5190')
    expect(effective.preview).toEqual({ host: '127.0.0.1', port: 5190, strictPort: true })
    expect(effective.server).toEqual({ host: '127.0.0.1', port: 5190, strictPort: true })
  })
})

describe('vite browser build contract', () => {
  // 验证所有 HTML 输入统一被收集为 MPA 入口
  it('registers every HTML harness as an MPA entry', startsChild, () => {
    const effective = loadViteBrowserConfig(undefined)
    const inputs = effective.inputs
    const keys = Object.keys(inputs)
    const browserTestsDir = path.resolve(__dirname, 'browser-tests')
    const htmlFiles = fs.readdirSync(browserTestsDir).filter((file) => file.endsWith('.html'))
    expect(inputs).toEqual(Object.fromEntries(
      htmlFiles.map((file) => [path.basename(file, '.html'), path.join(browserTestsDir, file)]),
    ))
    expect(keys).toContain('compaction-card')
    expect(keys).toContain('tool-card-harness')
    expect(keys).toContain('subagent-tree-harness')
    expect(keys).toContain('environment-install-harness')
    expect(keys).toContain('composer-editor-harness')
    expect(keys).toContain('composer-controls-harness')
    expect(keys).toContain('model-browser-harness')
    expect(keys).toContain('settings-catalog-harness')
    expect(keys).toContain('custom-message-queue-harness')
    expect(keys).toContain('resource-attachment-ide-harness')
    expect(keys).toContain('questionnaire-card-harness')
    expect(keys).toContain('canvas-editor-harness')
    expect(keys).toContain('chat-space-collaboration-harness')
  })

  // 验证静态构建目标与 MPA 模式
  it('configures mpa appType and isolated outDir', startsChild, () => {
    const effective = loadViteBrowserConfig(undefined)
    expect(effective.appType).toBe('mpa')
    expect(effective.outDir).toBe(path.resolve(__dirname, '../../reports/browser-site'))
    expect(effective.emptyOutDir).toBe(true)
  })
})

describe('package.json scripts contract', () => {
  // 验证保留通用与定向浏览器运行脚本
  it('configures test:browser and targeted project runners', () => {
    const manifest = JSON.parse(fs.readFileSync(path.resolve(__dirname, 'package.json'), 'utf8'))
    expect(manifest.scripts['test:browser']).toBe('npm run build:browser && playwright test')
    expect(manifest.scripts['test:layout']).toBe('npm run build:browser && playwright test --project layout')
    expect(manifest.scripts['test:pane']).toBe('npm run build:browser && playwright test --project pane')
    expect(manifest.scripts['test:install:browser']).toBe('npm run build:browser && playwright test --project install')
    expect(manifest.scripts['build:browser']).toBe('npm run check:version && vite build --config vite.browser.config.ts')
    expect(manifest.scripts['preview:browser']).toBe('vite preview --config vite.browser.config.ts')
    // 旧配置脚本必须不存在
    expect(manifest.scripts['build:layout']).toBeUndefined()
    expect(manifest.scripts['preview:layout']).toBeUndefined()
    expect(manifest.scripts['build:pane']).toBeUndefined()
  })
})
