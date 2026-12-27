import { existsSync } from 'node:fs'
import path from 'node:path'
import { javaImports, javaImportsForFile, mainJavaFiles } from './support/java.mjs'
import { fileLines, isWithin, relativeFromRoot, walkFiles } from './support/repository.mjs'

/**
 * Harness 的内部实现不是上层契约：平台业务包、apps 与 plugins 只可使用 api/spi 与文档声明的公开包；
 * 存储端口只供平台引擎适配包与 web 组合根使用，Builtin 存储端口只供 platform.harness.builtin 使用。
 */
const harnessPublicPrefixes = [
  'fun.fengwk.kkstudio.harness.api.',
  'fun.fengwk.kkstudio.harness.spi.',
  'fun.fengwk.kkstudio.harness.codec.',
  'fun.fengwk.kkstudio.harness.tool.',
  'fun.fengwk.kkstudio.harness.prompt.',
  'fun.fengwk.kkstudio.harness.environment.',
  'fun.fengwk.kkstudio.harness.model.',
  'fun.fengwk.kkstudio.harness.runtime.HarnessRuntime',
]
const harnessBuiltinPublicPrefixes = [
  'fun.fengwk.kkstudio.harness.builtin.driver.',
  'fun.fengwk.kkstudio.harness.builtin.port.',
]
const platformHarnessRoot =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/'
const platformHarnessBuiltinRoot = `${platformHarnessRoot}builtin/`
const platformTempRoot =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/temp/'
const harnessStoreRoots = [
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dispatch/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/',
]
const harnessStoreFiles = new Set([
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/package-info.java',
])

function harnessStoreAllowed(relativePath) {
  return (
    harnessStoreRoots.some((root) => isWithin(relativePath, root)) ||
    harnessStoreFiles.has(relativePath)
  )
}

export function checkHarnessPackageAccess(context) {
  for (const relativePath of mainJavaFiles(context, ['server/apps', 'server/plugins', 'server/platform'])) {
    const isPlatform = relativePath.startsWith('server/platform/')
    const isPlatformHarness = isWithin(relativePath, platformHarnessRoot)
    const isBuiltinAdapter = isWithin(relativePath, platformHarnessBuiltinRoot)
    const isLocalAdapter = isWithin(relativePath, `${platformHarnessRoot}local/`)
    for (const { imported, line } of javaImportsForFile(context, relativePath)) {
      if (!imported.startsWith('fun.fengwk.kkstudio.harness.')) {
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.spi.store.')) {
        if (harnessStoreAllowed(relativePath)) {
          continue
        }
        context.addError(
          `${relativePath}:${line}: only platform engine adapters may use harness.spi.store (${imported})`,
        )
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.builtin.port.store.')) {
        if (!isPlatformHarness) {
          context.addError(
            `${relativePath}:${line}: Builtin storage contracts are limited to platform.harness.* (${imported})`,
          )
        }
        if (
          imported === 'fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore' &&
          !isBuiltinAdapter
        ) {
          context.addError(
            `${relativePath}:${line}: Builtin storage port is limited to platform.harness.builtin (${imported})`,
          )
        }
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.builtin.')) {
        if (
          isBuiltinAdapter ||
          (isPlatform &&
            harnessBuiltinPublicPrefixes.some((prefix) => imported.startsWith(prefix)))
        ) {
          continue
        }
        context.addError(
          `${relativePath}:${line}: Builtin Driver internals are limited to platform.harness.builtin (${imported})`,
        )
        continue
      }
      if (isLocalAdapter && imported.startsWith('fun.fengwk.kkstudio.harness.local.')) {
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.runtime.')) {
        if (
          harnessPublicPrefixes.some((prefix) => imported.startsWith(prefix)) ||
          isPlatformHarness ||
          isWithin(relativePath, platformTempRoot)
        ) {
          continue
        }
        context.addError(
          `${relativePath}:${line}: runtime internals are limited to HarnessRuntime and platform engine adapters (${imported})`,
        )
        continue
      }
      if (harnessPublicPrefixes.some((prefix) => imported.startsWith(prefix))) {
        continue
      }
      context.addError(`${relativePath}:${line}: outside the public Harness boundary (${imported})`)
    }
  }
}

export function checkHarnessPlatformLayering(context) {
  const httpRoot = `${platformHarnessRoot}http/`
  const accessRoot = `${platformHarnessRoot}access/`
  const storePrefix = 'fun.fengwk.kkstudio.platform.harness.store.'
  const restrictedPrefixes = [
    'fun.fengwk.kkstudio.platform.orchestration.',
    'fun.fengwk.kkstudio.platform.interaction.',
  ]
  for (const relativePath of mainJavaFiles(context, [platformHarnessRoot])) {
    const isHttp = isWithin(relativePath, httpRoot)
    const isAccess = isWithin(relativePath, accessRoot)
    for (const { imported, line } of javaImportsForFile(context, relativePath)) {
      if (!isHttp && restrictedPrefixes.some((prefix) => imported.startsWith(prefix))) {
        context.addError(
          `${relativePath}:${line}: platform.harness.* except platform.harness.http must not import ${imported}`,
        )
      }
      if (isAccess && imported.startsWith(storePrefix)) {
        context.addError(`${relativePath}:${line}: platform.harness.access must not import ${imported}`)
      }
    }
  }
}

/**
 * S08：Studio 协作、CLI 与 Local 平台提示模板归平台资源；VisibleHistory 只消费公开字段白名单与
 * allowPrivateReplay 判定，不内嵌 Driver 字段表或模型组策略。
 */
export function checkDriverHistoryOwnership(context) {
  const forbiddenResources = [
    'server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/system/2-collaboration.md',
    'server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/system/3-kk-cli.md',
    'server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/local/platform.md',
  ]
  for (const relativePath of forbiddenResources) {
    if (existsSync(path.join(context.root, relativePath))) {
      context.addError(`${relativePath}: product prompt templates belong to platform resources`)
    }
  }

  const forbiddenTokens = ['2-collaboration.md', '3-kk-cli.md', 'prompts/local/platform.md']
  for (const relativePath of mainJavaFiles(context, ['server/harness'])) {
    for (const { line, text } of fileLines(context, relativePath)) {
      for (const token of forbiddenTokens) {
        if (text.includes(token)) {
          context.addError(
            `${relativePath}:${line}: product prompt templates must be assembled by platform (${token})`,
          )
        }
      }
    }
  }

  const visibleHistory =
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/history/VisibleHistory.java'
  if (existsSync(path.join(context.root, visibleHistory))) {
    for (const { line, text } of fileLines(context, visibleHistory)) {
      if (
        text.includes('modelGroup') ||
        text.includes('groupExecution') ||
        text.includes('"modelId"') ||
        text.includes('"effort"')
      ) {
        context.addError(
          `${visibleHistory}:${line}: VisibleHistory must consume Driver whitelists and allowPrivateReplay only`,
        )
      }
    }
  }
}

/** 手动压缩控制不穿透到 processor 实现。 */
export function checkManualCompactionBoundary(context) {
  const manualCompaction =
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/ManualCompactionControl.java'
  if (!existsSync(path.join(context.root, manualCompaction))) {
    context.addError(`missing manual compaction control: ${manualCompaction}`)
  }
  for (const { line, text } of fileLines(context, manualCompaction)) {
    if (text.includes('fun.fengwk.kkstudio.harness.runtime.processor.')) {
      context.addError(
        `${manualCompaction}:${line}: ManualCompactionControl must not depend on processor internals`,
      )
    }
  }
}

/** 阻塞执行必须经过显式准入；无界 per-task executor 只属于 Model 网关。 */
export function checkExecutionAdmissionBoundary(context) {
  const platformMain = path.join(context.root, 'server/platform/runtime/src/main/java')
  for (const filePath of walkFiles(platformMain).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(context, filePath)
    for (const { line, text } of fileLines(context, relativePath)) {
      if (
        (text.includes('newVirtualThreadPerTaskExecutor') ||
          text.includes('newThreadPerTaskExecutor')) &&
        path.basename(relativePath) !== 'ModelExecutionConfiguration.java'
      ) {
        context.addError(`${relativePath}:${line}: unbounded per-task executor bypasses admission`)
      }
    }
  }
  for (const [relativePath, tokens] of [
    [
      'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/ModelExecutionConfiguration.java',
      ['ConcurrencyAdmission', 'modelExecutionAdmission'],
    ],
    [
      'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/HarnessToolGatewayConfiguration.java',
      ['ConcurrencyAdmission', 'toolExecutionAdmission'],
    ],
  ]) {
    const source = context.read(relativePath)
    for (const token of tokens) {
      if (!source.includes(token)) {
        context.addError(`${relativePath}: missing explicit admission token '${token}'`)
      }
    }
  }
}
