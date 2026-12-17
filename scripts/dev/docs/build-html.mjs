#!/usr/bin/env node
/**
 * 将 docs/ 下的 Markdown 文档编译为 reports/docs/ 下的离线互链 HTML（供人类审阅阅读）。
 * Markdown 仍是仓库内唯一事实源；HTML 产物默认输出到已 .gitignore 的 reports/docs/。
 */

import { execFileSync } from 'node:child_process'
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { repositoryRoot } from '../lib/repo-root.mjs'

const HTMLVIEW_SKILL_SOURCE = 'fengwk/html-view-skill'
const HTMLVIEW_SKILL_NAME = 'html-view'

const HELP = `Usage: node scripts/dev/docs/build-html.mjs [paths...] [options]

Compile docs/**/*.md into offline cross-linked HTML under reports/docs/.
Automatically installs ${HTMLVIEW_SKILL_SOURCE} (${HTMLVIEW_SKILL_NAME}) into .workspace/skills/ via npx skills add when missing.

Arguments:
  paths...            Markdown files or directories under docs/ (defaults to all docs/)

Options:
  --out <dir>         Output root directory (default: <repo>/reports/docs)
  --type <type>       htmlview doc type: doc | explainer | tech-spec | report | plan (default: doc)
  --theme <theme>     htmlview theme (default: claude)
  --lang <lang>       Document language (default: zh-CN)
  --check             Run htmlview audit and htmlview check on each built file
  --htmlview <path>   Explicit path to htmlview CLI script (or set HTMLVIEW_BIN)
  --no-install        Do not auto-install html-view skill when missing
  -h, --help          Show this help
`

function parseArgs(argv) {
  const options = {
    targets: [],
    outDir: null,
    type: 'doc',
    theme: 'claude',
    lang: 'zh-CN',
    check: false,
    htmlview: null,
    autoInstall: true,
    help: false,
  }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (arg === '-h' || arg === '--help') {
      options.help = true
    } else if (arg === '--check') {
      options.check = true
    } else if (arg === '--no-install') {
      options.autoInstall = false
    } else if (arg === '--out' && i + 1 < argv.length) {
      options.outDir = argv[++i]
    } else if (arg === '--type' && i + 1 < argv.length) {
      options.type = argv[++i]
    } else if (arg === '--theme' && i + 1 < argv.length) {
      options.theme = argv[++i]
    } else if (arg === '--lang' && i + 1 < argv.length) {
      options.lang = argv[++i]
    } else if (arg === '--htmlview' && i + 1 < argv.length) {
      options.htmlview = argv[++i]
    } else if (arg.startsWith('-')) {
      throw new Error(`Unknown option: ${arg}`)
    } else {
      options.targets.push(arg)
    }
  }
  return options
}

function installLocalHtmlview(repoRoot) {
  const installRoot = path.join(repoRoot, '.workspace', 'skills')
  mkdirSync(installRoot, { recursive: true })
  process.stderr.write(
    `build-html: htmlview not found; installing ${HTMLVIEW_SKILL_SOURCE} (${HTMLVIEW_SKILL_NAME}) into ${path.relative(repoRoot, installRoot)}...\n`,
  )
  const npxCommand = process.platform === 'win32' ? 'npx.cmd' : 'npx'
  execFileSync(
    npxCommand,
    [
      '--yes',
      'skills',
      'add',
      HTMLVIEW_SKILL_SOURCE,
      '--skill',
      HTMLVIEW_SKILL_NAME,
      '--project',
      '--agent',
      'codex',
      '--yes',
      '--no-lockfile',
      '--no-gitignore',
      '--no-telemetry',
    ],
    {
      cwd: installRoot,
      stdio: ['ignore', 'pipe', 'pipe'],
      encoding: 'utf8',
    },
  )
  const installedBin = path.join(installRoot, '.agents', 'skills', HTMLVIEW_SKILL_NAME, 'scripts', 'htmlview')
  if (!existsSync(installedBin)) {
    throw new Error(`html-view skill installed, but htmlview CLI was not found at ${installedBin}`)
  }
  return installedBin
}

function resolveHtmlviewBin(repoRoot, explicit, autoInstall) {
  const candidates = [
    explicit,
    process.env.KK_STUDIO_HTMLVIEW_BIN,
    process.env.HTMLVIEW_BIN,
    path.join(repoRoot, '.workspace', 'skills', '.agents', 'skills', HTMLVIEW_SKILL_NAME, 'scripts', 'htmlview'),
    path.join(repoRoot, '.agents', 'skills', HTMLVIEW_SKILL_NAME, 'scripts', 'htmlview'),
    path.join(os.homedir(), '.agents', 'skills', HTMLVIEW_SKILL_NAME, 'scripts', 'htmlview'),
    path.join(os.homedir(), '.gemini', 'config', 'skills', HTMLVIEW_SKILL_NAME, 'scripts', 'htmlview'),
  ].filter(Boolean)
  for (const candidate of candidates) {
    const resolved = path.resolve(candidate)
    if (existsSync(resolved)) {
      return { command: process.execPath, prefixArgs: [resolved] }
    }
  }
  try {
    const lookupCommand = process.platform === 'win32' ? 'where' : 'which'
    const found = execFileSync(lookupCommand, ['htmlview'], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    })
      .split(/\r?\n/u)[0]
      .trim()
    if (found) {
      return { command: found, prefixArgs: [] }
    }
  } catch {
    // Fall through to auto-install or error.
  }
  if (autoInstall) {
    return { command: process.execPath, prefixArgs: [installLocalHtmlview(repoRoot)] }
  }
  throw new Error(
    `Cannot locate htmlview CLI. Re-run without --no-install to auto-install ${HTMLVIEW_SKILL_SOURCE}, or set HTMLVIEW_BIN=/path/to/htmlview.`,
  )
}

function walkMarkdown(entryPath) {
  const stats = statSync(entryPath)
  if (stats.isFile()) {
    if (!entryPath.endsWith('.md')) {
      throw new Error(`Target is not a Markdown file: ${entryPath}`)
    }
    return [entryPath]
  }
  if (!stats.isDirectory()) {
    return []
  }
  const results = []
  for (const entry of readdirSync(entryPath, { withFileTypes: true })) {
    const child = path.join(entryPath, entry.name)
    if (entry.isDirectory()) {
      results.push(...walkMarkdown(child))
    } else if (entry.isFile() && entry.name.endsWith('.md')) {
      results.push(child)
    }
  }
  return results.sort()
}

function resolveInputs(repoRoot, docsRoot, targets) {
  const rawTargets = targets.length > 0 ? targets : [docsRoot]
  const unique = new Set()
  for (const raw of rawTargets) {
    const candidate = path.isAbsolute(raw) ? raw : path.resolve(repoRoot, raw)
    if (!existsSync(candidate)) {
      throw new Error(`Path does not exist: ${raw}`)
    }
    for (const file of walkMarkdown(candidate)) {
      const relative = path.relative(docsRoot, file)
      if (relative.startsWith('..') || path.isAbsolute(relative)) {
        throw new Error(`Markdown file must reside inside docs/: ${file}`)
      }
      unique.add(file)
    }
  }
  return [...unique].sort()
}

const HASH_COMMENT_MARKER = '__KK_HTMLVIEW_HASH_COMMENT__'

function protectFencedHashComments(markdown) {
  let fence = null
  let modified = false
  const lines = markdown.split(/\r?\n/u).map((line) => {
    const fenceMatch = line.match(/^\s*(`{3,}|~{3,})/u)
    if (fenceMatch) {
      const marker = fenceMatch[1][0]
      fence = fence === null ? marker : fence === marker ? null : fence
      return line
    }
    if (fence !== null && /^#(?:\s|$)/u.test(line)) {
      modified = true
      return `${HASH_COMMENT_MARKER}${line.slice(1)}`
    }
    return line
  })
  return { modified, text: lines.join('\n') }
}

function prepareSourceForHtmlview(sourceFile, docsRoot, stagingRoot) {
  const markdown = readFileSync(sourceFile, 'utf8')
  const { modified, text } = protectFencedHashComments(markdown)
  if (!modified) {
    return sourceFile
  }
  const relative = path.relative(docsRoot, sourceFile)
  const stagedFile = path.join(stagingRoot, relative)
  mkdirSync(path.dirname(stagedFile), { recursive: true })
  writeFileSync(stagedFile, text, 'utf8')
  return stagedFile
}

function restoreFencedHashComments(htmlFile) {
  const html = readFileSync(htmlFile, 'utf8')
  if (!html.includes(HASH_COMMENT_MARKER)) {
    return
  }
  writeFileSync(htmlFile, html.replaceAll(HASH_COMMENT_MARKER, '#'), 'utf8')
}

function githubHeadingSlug(rawHeadingHtml) {
  const plain = rawHeadingHtml
    .replace(/<[^>]+>/gu, '')
    .replace(/&amp;/gu, '&')
    .replace(/&lt;/gu, '<')
    .replace(/&gt;/gu, '>')
    .replace(/&quot;/gu, '"')
    .replace(/&#39;/gu, "'")
    .trim()
    .toLowerCase()
  return plain
    .replace(/[^\p{Letter}\p{Number}\s_-]/gu, '')
    .replace(/\s+/gu, '-')
}

function indexAndAttachHeadingIds(htmlFile) {
  const html = readFileSync(htmlFile, 'utf8')
  const slugToId = new Map()
  const existingIds = new Set()
  const slugCounts = new Map()
  let changed = false

  for (const match of html.matchAll(/\bid="([^"]+)"/gu)) {
    existingIds.add(match[1])
  }

  const updated = html.replace(/<(h[2-6])(\s+id="([^"]+)")?([^>]*)>([\s\S]*?)<\/\1>/gu, (full, tag, idAttr, existingId, rest, inner) => {
    const baseSlug = githubHeadingSlug(inner)
    if (!baseSlug) {
      return full
    }
    const count = slugCounts.get(baseSlug) ?? 0
    slugCounts.set(baseSlug, count + 1)
    const slug = count === 0 ? baseSlug : `${baseSlug}-${count}`
    if (existingId) {
      slugToId.set(slug, existingId)
      return full
    }
    let assignedId = slug
    let suffix = 1
    while (existingIds.has(assignedId)) {
      assignedId = `${slug}-${suffix}`
      suffix += 1
    }
    existingIds.add(assignedId)
    slugToId.set(slug, assignedId)
    changed = true
    return `<${tag} id="${assignedId}"${rest}>${inner}</${tag}>`
  })

  if (changed) {
    writeFileSync(htmlFile, updated, 'utf8')
  }
  return { slugToId, existingIds }
}

function resolveAnchorId(rawFragment, anchorIndex) {
  if (!rawFragment || !rawFragment.startsWith('#') || !anchorIndex) {
    return rawFragment
  }
  let decoded
  try {
    decoded = decodeURIComponent(rawFragment.slice(1))
  } catch {
    return rawFragment
  }
  if (anchorIndex.existingIds.has(decoded)) {
    return `#${decoded}`
  }
  const mapped = anchorIndex.slugToId.get(decoded.toLowerCase()) ?? anchorIndex.slugToId.get(decoded)
  return mapped ? `#${mapped}` : rawFragment
}

function rewriteDocLinksToHtml(htmlFile, docsRoot, stagingRoot, outRoot, builtOutputs, anchorIndices) {
  const html = readFileSync(htmlFile, 'utf8')
  const htmlDir = path.dirname(htmlFile)
  const selfIndex = anchorIndices.get(htmlFile)
  let changed = false

  const updated = html.replace(/href="([^"]+)"/gu, (fullMatch, rawHref) => {
    if (rawHref.startsWith('#')) {
      const resolved = resolveAnchorId(rawHref, selfIndex)
      if (resolved !== rawHref) {
        changed = true
        return `href="${resolved}"`
      }
      return fullMatch
    }
    if (rawHref.startsWith('//') || /^[a-z][a-z\d+.-]*:/iu.test(rawHref)) {
      return fullMatch
    }
    const hashIndex = rawHref.indexOf('#')
    const linkPath = hashIndex >= 0 ? rawHref.slice(0, hashIndex) : rawHref
    const fragment = hashIndex >= 0 ? rawHref.slice(hashIndex) : ''
    if (!linkPath.endsWith('.md')) {
      return fullMatch
    }
    let decodedPath
    try {
      decodedPath = decodeURIComponent(linkPath)
    } catch {
      return fullMatch
    }
    const targetAbsolute = path.resolve(htmlDir, decodedPath)
    let relativeToDocs = path.relative(docsRoot, targetAbsolute)
    if (relativeToDocs.startsWith('..') || path.isAbsolute(relativeToDocs)) {
      relativeToDocs = path.relative(stagingRoot, targetAbsolute)
    }
    if (relativeToDocs.startsWith('..') || path.isAbsolute(relativeToDocs)) {
      return fullMatch
    }
    const targetHtml = path.join(outRoot, relativeToDocs.replace(/\.md$/u, '.html'))
    if (!builtOutputs.has(targetHtml) && !existsSync(targetHtml)) {
      return fullMatch
    }
    const nextRelative = path.relative(htmlDir, targetHtml).split(path.sep).join('/')
    const resolvedFragment = resolveAnchorId(fragment, anchorIndices.get(targetHtml))
    changed = true
    return `href="${nextRelative}${resolvedFragment}"`
  })

  if (changed) {
    writeFileSync(htmlFile, updated, 'utf8')
  }
}

function runHtmlview(bin, args) {
  execFileSync(bin.command, [...bin.prefixArgs, ...args], {
    stdio: ['ignore', 'pipe', 'pipe'],
    encoding: 'utf8',
  })
}

function main() {
  const options = parseArgs(process.argv.slice(2))
  if (options.help) {
    process.stdout.write(HELP)
    return
  }

  const repoRoot = repositoryRoot()
  const docsRoot = path.join(repoRoot, 'docs')
  const outRoot = options.outDir ? path.resolve(options.outDir) : path.join(repoRoot, 'reports', 'docs')
  const htmlview = resolveHtmlviewBin(repoRoot, options.htmlview, options.autoInstall)
  const sources = resolveInputs(repoRoot, docsRoot, options.targets)
  if (sources.length === 0) {
    throw new Error('No Markdown files found to compile.')
  }

  const pairs = sources.map((sourceFile) => {
    const relative = path.relative(docsRoot, sourceFile)
    const outFile = path.join(outRoot, relative.replace(/\.md$/u, '.html'))
    return { sourceFile, outFile, relative }
  })
  const builtOutputs = new Set(pairs.map((pair) => pair.outFile))

  const stagingRoot = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-docs-html-'))
  try {
    for (const { sourceFile, outFile } of pairs) {
      mkdirSync(path.dirname(outFile), { recursive: true })
      const inputFile = prepareSourceForHtmlview(sourceFile, docsRoot, stagingRoot)
      runHtmlview(htmlview, [
        'doc',
        'build',
        inputFile,
        '--out',
        outFile,
        '--type',
        options.type,
        '--theme',
        options.theme,
        '--lang',
        options.lang,
        '--force',
      ])
    }

    const anchorIndices = new Map()
    for (const { outFile } of pairs) {
      restoreFencedHashComments(outFile)
      anchorIndices.set(outFile, indexAndAttachHeadingIds(outFile))
    }

    for (const { outFile } of pairs) {
      rewriteDocLinksToHtml(outFile, docsRoot, stagingRoot, outRoot, builtOutputs, anchorIndices)
    }
  } finally {
    rmSync(stagingRoot, { recursive: true, force: true })
  }

  if (options.check) {
    for (const { outFile } of pairs) {
      runHtmlview(htmlview, ['audit', outFile])
      runHtmlview(htmlview, ['check', outFile])
    }
  }

  for (const { outFile } of pairs) {
    process.stdout.write(`${outFile}\n`)
  }
}

try {
  main()
} catch (error) {
  const detail = error?.stderr ? String(error.stderr).trim() : error?.stdout ? String(error.stdout).trim() : ''
  const message = error instanceof Error ? error.message : String(error)
  process.stderr.write(`build-html: ${message}${detail ? `\n${detail}` : ''}\n`)
  process.exit(1)
}
