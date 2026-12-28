#!/usr/bin/env node
/**
 * Verify that the repository version is aligned: the root POM `<version>`, its
 * `kk-studio.version` property, the daemon version, the daemon IDE extension package version,
 * the frontend package version, the project's own two version fields in the frontend lock file and,
 * when `RELEASE_TAG` is provided, the release tag must match. Dependency entries in the lock file
 * are not project versions and are never compared.
 * No version is hard-coded here, so bumping the version never requires editing this script or the
 * workflow that runs it.
 *
 * Shell scripts must derive the distribution Fat JAR name from the root POM version: a pinned
 * `kk-studio-web-<version>.jar` is reported as a mismatch instead of silently breaking after a
 * version bump.
 *
 * Absent `RELEASE_TAG` checks only the repository's internal versions. An explicitly supplied tag,
 * including a blank or otherwise invalid value, is always checked and never ignored.
 *
 * Usage (from the repository root): `node scripts/dev/verify/repository/check-version-alignment.mjs`
 * Release: `RELEASE_TAG=v1.2.3 node scripts/dev/verify/repository/check-version-alignment.mjs`
 */

import { existsSync, readFileSync, readdirSync } from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

import { repositoryRoot } from '../../lib/repo-root.mjs'

const DAEMON_VERSION_DECLARATION = /^var DaemonVersion\s*=\s*"([^"\r\n]+)"\s*$/gm
// 脚本里的发行 Fat JAR 引用；版本段必须由 shell 展开，否则版本升级后指向不存在的产物。
const DISTRIBUTION_JAR_REFERENCE = /kk-studio-web-([^\s'"`]+)\.jar/g
const SHELL_EXPANDED_VERSION = /^\$(?:\{[A-Za-z_][A-Za-z0-9_]*\}|[A-Za-z_][A-Za-z0-9_]*)$/

/** The text of the first `<name>` element, or throws when it is absent or blank. */
function requiredText(xml, name, label) {
  const match = new RegExp(`<${name.replace('.', '\\.')}>([^<]*)</${name.replace('.', '\\.')}>`).exec(xml)
  const value = match?.[1].trim()
  if (!value) {
    throw new Error(`cannot read ${label} from server/pom.xml`)
  }
  return value
}

/** 缺失、空值或非字符串的版本字段无法判定，直接失败。 */
function requiredVersion(value, label) {
  if (typeof value !== 'string' || value.trim() === '') {
    throw new Error(`cannot read ${label}`)
  }
  return value.trim()
}

/** 版本常量必须恰好声明一次字面量；缺失、重复或非字面量都无法可靠判定，直接失败。 */
function requiredDaemonVersion(source) {
  const matches = [...source.matchAll(DAEMON_VERSION_DECLARATION)]
  if (matches.length !== 1) {
    throw new Error('cannot read exactly one literal DaemonVersion declaration from environment/internal/config/version.go')
  }
  return matches[0][1]
}

/** 返回 `{ expected, mismatches }`；未提供 tag 时只比较仓库内部版本。 */
export function checkAlignment({
  pomXml,
  ideExtensionPackageJson,
  frontendPackageJson,
  frontendPackageLockJson,
  daemonConfig,
  tag,
}) {
  // The project's own coordinates come before its dependencies; the parent block carries a different version.
  const withoutParent = pomXml.replace(/<!--[\s\S]*?-->/g, '').replace(/<parent>[\s\S]*?<\/parent>/, '')
  const expected = requiredText(withoutParent, 'version', 'the root <version>')
  const properties = /<properties>([\s\S]*?)<\/properties>/.exec(withoutParent)?.[1] ?? ''
  const declared = requiredText(properties, 'kk-studio.version', 'the kk-studio.version property')
  const sources = {
    'server/pom.xml <version>': expected,
    'server/pom.xml kk-studio.version': declared,
  }
  if (ideExtensionPackageJson !== undefined) {
    const ideExtensionVersion = JSON.parse(ideExtensionPackageJson).version
    if (typeof ideExtensionVersion !== 'string' || ideExtensionVersion.trim() === '') {
      throw new Error('cannot read the daemon IDE extension package version')
    }
    sources['environment/ide-extension/package.json version'] = ideExtensionVersion.trim()
  }
  if (frontendPackageJson !== undefined) {
    const frontendVersion = JSON.parse(frontendPackageJson).version
    sources['client/web/package.json version'] = requiredVersion(frontendVersion, 'the frontend package version')
    if (frontendPackageLockJson === undefined) {
      throw new Error('cannot read client/web/package-lock.json')
    }
    const lock = JSON.parse(frontendPackageLockJson)
    sources['client/web/package-lock.json version'] =
      requiredVersion(lock?.version, 'the frontend lock file version')
    const workspace = lock?.packages && typeof lock.packages === 'object' && !Array.isArray(lock.packages)
      ? lock.packages['']
      : undefined
    if (!workspace || typeof workspace !== 'object' || Array.isArray(workspace)) {
      throw new Error('cannot read the frontend lock file workspace entry packages[""]')
    }
    sources['client/web/package-lock.json packages[""].version'] =
      requiredVersion(workspace.version, 'the frontend lock file workspace version')
  }
  if (daemonConfig === undefined) {
    throw new Error('cannot read the daemon version from environment/internal/config/version.go')
  }
  sources['environment/internal/config/version.go DaemonVersion'] = requiredDaemonVersion(daemonConfig)
  if (tag !== undefined) {
    if (typeof tag !== 'string' || !/^v[0-9A-Za-z._+-]{1,64}$/.test(tag)) {
      throw new Error(`invalid RELEASE_TAG ${JSON.stringify(tag)}`)
    }
    const tagVersion = tag.slice(1)
    sources[`release tag ${JSON.stringify(tag)}`] = tagVersion
  }
  const mismatches = Object.entries(sources)
    .filter(([, value]) => value !== expected)
    .map(([label, value]) => `${label} is ${JSON.stringify(value)}, expected ${JSON.stringify(expected)}`)
  return { expected, mismatches }
}

/** 返回写死发行 JAR 版本的脚本引用；`sources` 是 `{ path, text }` 列表。 */
function checkScriptJarVersions(sources) {
  const mismatches = []
  for (const { path: file, text } of sources) {
    text.split('\n').forEach((line, index) => {
      for (const [, version] of line.matchAll(DISTRIBUTION_JAR_REFERENCE)) {
        if (!SHELL_EXPANDED_VERSION.test(version)) {
          mismatches.push(
            `${file}:${index + 1} hard-codes the distribution JAR version in ` +
              `${JSON.stringify(`kk-studio-web-${version}.jar`)}; derive it from the root POM version`,
          )
        }
      }
    })
  }
  return mismatches
}

/** `directory` 下全部 `pom.xml`（递归，跳过 target 等构建输出目录）。 */
function modulePoms(directory, prefix = 'server') {
  if (!existsSync(directory)) {
    return []
  }
  const files = []
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    if (entry.isDirectory() && (entry.name === 'target' || entry.name === 'build')) {
      continue
    }
    const relative = `${prefix}/${entry.name}`
    const absolute = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      files.push(...modulePoms(absolute, relative))
    } else if (entry.isFile() && entry.name === 'pom.xml' && relative !== 'server/pom.xml') {
      files.push({ path: relative, xml: readFileSync(absolute, 'utf8') })
    }
  }
  return files
}

/** 受管模块本项目 parent 的版本必须存在且与 server/pom.xml 项目版本一致；外部 parent 跳过。 */
function checkModuleParentVersions(files, projectGroupId, expected) {
  const mismatches = []
  for (const { path: file, xml } of files) {
    const clean = xml.replace(/<!--[\s\S]*?-->/g, '')
    const parent = /<parent>([\s\S]*?)<\/parent>/.exec(clean)?.[1]
    if (!parent) {
      mismatches.push(`${file} is missing a project <parent>`)
      continue
    }
    const parentGroupId = /<groupId>([^<]*)<\/groupId>/.exec(parent)?.[1].trim()
    if (parentGroupId !== projectGroupId) {
      continue
    }
    const parentVersion = /<version>([^<]*)<\/version>/.exec(parent)?.[1].trim()
    if (parentVersion !== expected) {
      mismatches.push(`${file} parent version is ${JSON.stringify(parentVersion ?? null)}, expected ${JSON.stringify(expected)}`)
    }
  }
  return mismatches
}

/** `directory` 下全部 `*.sh` 源文件（递归）。 */
function shellSources(directory, prefix = 'scripts') {
  if (!existsSync(directory)) {
    return []
  }
  const sources = []
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    const relative = `${prefix}/${entry.name}`
    const absolute = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      sources.push(...shellSources(absolute, relative))
    } else if (entry.isFile() && entry.name.endsWith('.sh')) {
      sources.push({ path: relative, text: readFileSync(absolute, 'utf8') })
    }
  }
  return sources
}

export function main(root = repositoryRoot(), tag = process.env.RELEASE_TAG) {
  let result
  let ideExtensionChecked = false
  let frontendChecked = false
  let frontendLockChecked = false
  try {
    const ideExtensionPath = path.join(root, 'environment/ide-extension/package.json')
    const ideExtensionPackageJson = existsSync(ideExtensionPath)
      ? readFileSync(ideExtensionPath, 'utf8')
      : undefined
    ideExtensionChecked = ideExtensionPackageJson !== undefined
    const frontendPath = path.join(root, 'client/web/package.json')
    const frontendPackageJson = existsSync(frontendPath)
      ? readFileSync(frontendPath, 'utf8')
      : undefined
    frontendChecked = frontendPackageJson !== undefined
    const frontendLockPath = path.join(root, 'client/web/package-lock.json')
    const frontendPackageLockJson = existsSync(frontendLockPath)
      ? readFileSync(frontendLockPath, 'utf8')
      : undefined
    frontendLockChecked = frontendChecked && frontendPackageLockJson !== undefined
    const daemonVersionPath = path.join(root, 'environment/internal/config/version.go')
    const daemonConfig = readFileSync(daemonVersionPath, 'utf8')
    const pomXml = readFileSync(path.join(root, 'server/pom.xml'), 'utf8')
    result = checkAlignment({
      pomXml,
      ideExtensionPackageJson,
      frontendPackageJson,
      frontendPackageLockJson,
      daemonConfig,
      tag,
    })
    result.mismatches.push(...checkScriptJarVersions(shellSources(path.join(root, 'scripts'))))
    const rootPom = pomXml
      .replace(/<!--[\s\S]*?-->/g, '')
      .replace(/<parent>[\s\S]*?<\/parent>/, '')
    const projectGroupId = requiredText(rootPom, 'groupId', 'the root <groupId>')
    result.mismatches.push(
      ...checkModuleParentVersions(modulePoms(path.join(root, 'server')), projectGroupId, result.expected),
    )
  } catch (error) {
    process.stderr.write(`${error.message}\n`)
    return 1
  }
  if (result.mismatches.length > 0) {
    process.stderr.write(`repository version alignment failed:\n${result.mismatches.map((line) => `- ${line}\n`).join('')}`)
    return 1
  }
  const sourceList = [
    'server/pom.xml',
    'kk-studio.version',
    ...(ideExtensionChecked ? ['environment/ide-extension/package.json'] : []),
    ...(frontendChecked ? ['client/web/package.json'] : []),
    ...(frontendLockChecked ? ['client/web/package-lock.json'] : []),
    'environment/internal/config/version.go',
  ]
  const sources = `${sourceList.slice(0, -1).join(', ')} and ${sourceList[sourceList.length - 1]}`
  const tagSuffix = tag === undefined ? '' : ` and release tag ${tag}`
  process.stdout.write(`repository version ${result.expected} is aligned across ${sources}${tagSuffix}\n`)
  return 0
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  process.exitCode = main()
}
