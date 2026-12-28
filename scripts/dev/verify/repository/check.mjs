#!/usr/bin/env node
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { repositoryRoot as resolveDefaultRoot } from '../../lib/repo-root.mjs'
import { checkWebArchitecture, checkPlatformCompositionBoundary } from './rules/composition.mjs'
import { checkDocsDag } from './rules/docs-dag.mjs'
import {
  checkFixedLayout,
  checkHeadings,
  checkInlineSourcePaths,
  checkLinks,
  checkReferenceDescriptions,
  documentPaths,
} from './rules/docs.mjs'
import { checkEnvironmentLayering } from './rules/environment.mjs'
import {
  checkDriverHistoryOwnership,
  checkExecutionAdmissionBoundary,
  checkHarnessPackageAccess,
  checkHarnessPlatformLayering,
  checkManualCompactionBoundary,
} from './rules/harness.mjs'
import {
  checkModuleBoundaries,
  checkPackageInfo,
  checkUniquePackages,
} from './rules/modules.mjs'
import {
  checkPackageRoots,
  checkPlatformLayering,
  checkProductionPackageCycles,
} from './rules/packages.mjs'
import { checkReleaseGuards } from './rules/release.mjs'
import {
  checkSchemaConventions,
  checkSchemaDocumentColumns,
} from './rules/schema.mjs'
import { checkNoSessionArtifacts } from './rules/session-artifacts.mjs'
import { checkTableOwnership } from './rules/tables.mjs'
import { checkVirtualThreadWaitNotifyBoundary } from './rules/virtual-threads.mjs'

function resolveRepositoryRoot() {
  const args = process.argv.slice(2)
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--root' && i + 1 < args.length) {
      return path.resolve(args[i + 1])
    }
  }
  return resolveDefaultRoot()
}

const repositoryRoot = resolveRepositoryRoot()
const errors = []
const fileCache = new Map()
const parsedCache = new Map()
const context = {
  root: repositoryRoot,
  cache: parsedCache,
  addError(message) {
    errors.push(message)
  },
  read(relativePath) {
    if (!fileCache.has(relativePath)) {
      try {
        fileCache.set(relativePath, readFileSync(path.join(repositoryRoot, relativePath), 'utf8'))
      } catch (error) {
        context.addError(`${relativePath}: failed to read file (${error?.code || error?.message})`)
        fileCache.set(relativePath, '')
      }
    }
    return fileCache.get(relativePath)
  },
}

checkReleaseGuards(context)
checkFixedLayout(context)
checkHeadings(context)
checkLinks(context)
checkDocsDag(context)
checkReferenceDescriptions(context)
checkInlineSourcePaths(context)
checkModuleBoundaries(context)
checkWebArchitecture(context)
checkHarnessPackageAccess(context)
checkHarnessPlatformLayering(context)
checkDriverHistoryOwnership(context)
checkTableOwnership(context)
checkSchemaDocumentColumns(context)
checkSchemaConventions(context)
checkManualCompactionBoundary(context)
checkPackageRoots(context)
checkPlatformLayering(context)
checkProductionPackageCycles(context)
checkEnvironmentLayering(context)
checkVirtualThreadWaitNotifyBoundary(context)
checkExecutionAdmissionBoundary(context)
checkPlatformCompositionBoundary(context)
checkUniquePackages(context)
checkPackageInfo(context)
checkNoSessionArtifacts(context)

if (errors.length > 0) {
  console.error(`FAIL docs (${errors.length} error${errors.length === 1 ? '' : 's'})`)
  for (const error of errors) {
    console.error(`- ${error}`)
  }
  process.exitCode = 1
} else {
  console.log(`PASS docs (${documentPaths.length} fixed documents)`)
}
