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
  'fun.fengwk.kkstudio.harness.contributor.api.',
  'fun.fengwk.kkstudio.harness.contributor.builtin.',
  'fun.fengwk.kkstudio.harness.tool.',
  'fun.fengwk.kkstudio.harness.prompt.',
  'fun.fengwk.kkstudio.harness.environment.',
  'fun.fengwk.kkstudio.harness.model.',
  'fun.fengwk.kkstudio.harness.runtime.HarnessRuntime',
]
const harnessPublicValueImports = new Set([
  'fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry',
  'fun.fengwk.kkstudio.harness.spi.store.UuidOrder',
])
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
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/GroupCooldownRepository.java',
])
const webHarnessStoreCompositionFiles = new Set([
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessEnvironmentConfiguration.java',
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessProcessorConfiguration.java',
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeConfiguration.java',
])

function harnessStoreAllowed(relativePath) {
  return (
    harnessStoreRoots.some((root) => isWithin(relativePath, root)) ||
    harnessStoreFiles.has(relativePath) ||
    webHarnessStoreCompositionFiles.has(relativePath)
  )
}

export function checkHarnessPackageAccess(context) {
  for (const relativePath of mainJavaFiles(context)) {
    if (relativePath.startsWith('server/web/')) {
      continue
    }
    const isPlatform = relativePath.startsWith('server/platform/')
    const isPlatformHarness = isWithin(relativePath, platformHarnessRoot)
    const isBuiltinAdapter = isWithin(relativePath, platformHarnessBuiltinRoot)
    const isLocalAdapter = isWithin(relativePath, `${platformHarnessRoot}local/`)
    for (const { imported, line } of javaImportsForFile(context, relativePath)) {
      if (!imported.startsWith('fun.fengwk.kkstudio.harness.')) {
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.spi.store.')) {
        if (
          imported === 'fun.fengwk.kkstudio.harness.spi.store.UuidOrder' ||
          harnessStoreAllowed(relativePath)
        ) {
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
          harnessPublicValueImports.has(imported) ||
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
  for (const relativePath of mainJavaFiles(context)) {
    if (!isWithin(relativePath, platformHarnessRoot)) {
      continue
    }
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

const harnessCatalogImport = 'fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog'
const harnessCatalogImporters = new Set([
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/FrozenRuntimeToolCatalog.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/RuntimeToolCatalogSource.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/GatewayRun.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginCatalogSnapshot.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginRuntimeToolCatalogSource.java',
])
const harnessCatalogConsumers = [
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/thread/command/DatabaseAgentTurnContextResolver.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/ToolExecutionGateway.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentConfigValidator.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/ToolCatalogQueryService.java',
]
const harnessCatalogGatewayRun =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/GatewayRun.java'

/** HarnessCatalog 只用于目录构建、装配与元数据校验，工具查找统一走 RuntimeToolCatalog。 */
export function checkHarnessCatalogBoundary(context) {
  const platformMain = 'server/platform/runtime/src/main/java'
  for (const { file, imported, line } of javaImports(context, path.join(context.root, platformMain))) {
    if (imported === harnessCatalogImport && !harnessCatalogImporters.has(file)) {
      context.addError(`${file}:${line}: HarnessCatalog imports are limited to catalog builders and wiring`)
    }
  }
  for (const relativePath of harnessCatalogConsumers) {
    if (!existsSync(path.join(context.root, relativePath))) {
      context.addError(`missing HarnessCatalog consumer: ${relativePath}`)
      continue
    }
    const source = context.read(relativePath)
    if (!source.includes('RuntimeToolCatalog')) {
      context.addError(`${relativePath}: HarnessCatalog consumer must use RuntimeToolCatalog`)
    }
    if (
      relativePath.endsWith('DatabaseAgentTurnContextResolver.java') ||
      relativePath.endsWith('ToolExecutionGateway.java') ||
      relativePath.endsWith('AgentConfigValidator.java')
    ) {
      if (!source.includes('import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;')) {
        context.addError(`${relativePath}: must import RuntimeToolCatalogSource`)
      }
    }
    if (
      !relativePath.endsWith('ToolExecutionGateway.java') &&
      source.includes('HarnessCatalog')
    ) {
      context.addError(`${relativePath}: must not reference HarnessCatalog`)
    }
  }
  const gatewayRun = context.read(harnessCatalogGatewayRun)
  if (!gatewayRun.includes(`import ${harnessCatalogImport};`)) {
    context.addError(`${harnessCatalogGatewayRun}: must import HarnessCatalog for metadata`)
  }
  for (const token of [
    'harnessCatalog.findTool',
    'harnessCatalog.selectableTools',
    'harnessCatalog.tools()',
  ]) {
    if (gatewayRun.includes(token)) {
      context.addError(`${harnessCatalogGatewayRun}: must not look up tools via ${token}`)
    }
  }
  const gateway = context.read(harnessCatalogConsumers[1])
  if (!gateway.includes('toolCatalogSource.acquire')) {
    context.addError(`${harnessCatalogConsumers[1]}: must acquire the catalog epoch before tool access`)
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
