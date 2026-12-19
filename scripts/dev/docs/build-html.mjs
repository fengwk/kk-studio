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
import { fileURLToPath, pathToFileURL } from 'node:url'
import { repositoryRoot } from '../lib/repo-root.mjs'

const HTMLVIEW_SKILL_SOURCE = 'fengwk/html-view-skill'
const HTMLVIEW_SKILL_NAME = 'html-view'

const HELP = `Usage: node scripts/dev/docs/build-html.mjs [paths...] [options]

Compile docs/**/*.md into offline cross-linked HTML under reports/docs/.
Check local links and anchors; full builds also check reachability from system-design.html.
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

function headingSlug(text) {
  return text.trim().toLowerCase()
    .replace(/[^\p{Letter}\p{Number}\s_-]/gu, '')
    .replace(/\s/gu, '-')
}

function uniqueSlug(text, used) {
  const base = headingSlug(text)
  let slug = base
  for (let i = 1; used.has(slug); i += 1) {
    slug = `${base}-${i}`
  }
  used.add(slug)
  return slug
}

function readMarkdown(file) {
  const headings = []
  const slugs = new Set()
  let fence = null
  const text = readFileSync(file, 'utf8').split(/\r?\n/u).map((line) => {
    const marker = line.match(/^\s*(`{3,}|~{3,})/u)?.[1]
    if (fence) {
      if (marker?.startsWith(fence) && line.trim() === marker) {
        fence = null
      }
      return line.replace(/^#(?=\s|$)/u, HASH_COMMENT_MARKER)
    }
    if (marker) {
      fence = marker
    }
    const heading = line.match(/^\s*(#{1,6})\s+(.+)/u)
    if (heading) {
      const title = heading[2].replace(/\[([^\]]+)\]\([^)]+\)/gu, '$1').replace(/<[^>]+>/gu, '')
      headings.push({ level: heading[1].length, slug: uniqueSlug(title, slugs) })
    }
    return line
  }).join('\n')
  return { text, headings, slugs }
}

function decodeHtml(text) {
  return text.replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&quot;', '"')
    .replaceAll('&#39;', "'").replaceAll('&amp;', '&')
}

function escapeAttribute(text) {
  return text.replaceAll('&', '&amp;').replaceAll('"', '&quot;').replaceAll('<', '&lt;')
}

function htmlIds(html) {
  return new Set(Array.from(html.matchAll(/<[a-z][^>]*?\sid="([^"]+)"/giu), (match) => decodeHtml(match[1])))
}

// htmlview 会移除连续的手写标题编号。按正文标题顺序保留 Markdown 和显示标题两种定位方式。
function indexHeadings(html, headings) {
  const ids = htmlIds(html)
  const aliases = new Map()
  const displayed = new Set()
  let position = 0
  const updated = html.replace(/<h([1-6])([^>]*)>([\s\S]*?)<\/h\1>/gu, (full, level, attrs, inner) => {
    const slug = uniqueSlug(decodeHtml(inner.replace(/<[^>]+>/gu, '')), displayed)
    const original = headings[position++]
    const existing = attrs.match(/\sid="([^"]+)"/u)?.[1]
    const id = existing ? decodeHtml(existing) : uniqueSlug(slug || 'heading', ids)
    aliases.set(slug, id)
    if (original?.level === Number(level)) {
      aliases.set(original.slug, id)
    }
    return existing ? full : `<h${level} id="${id}"${attrs}>${inner}</h${level}>`
  })
  return { html: updated, ids, aliases }
}

function relativeUrl(from, to) {
  const relative = path.relative(path.dirname(from), to)
  if (path.isAbsolute(relative)) {
    return pathToFileURL(to).href
  }
  return relative.split(path.sep).map(encodeURIComponent).join('/') || '.'
}

const ANCHOR = /<a\b[^>]*?\shref="([^"]*)"[^>]*>/gu

function localLink(href, file) {
  if (href.startsWith('//') || /^(?!file:)[a-z][a-z\d+.-]*:/iu.test(href)) {
    return null
  }
  try {
    const url = new URL(decodeHtml(href), pathToFileURL(file))
    return { file: fileURLToPath(url), search: url.search, fragment: decodeURIComponent(url.hash.slice(1)) }
  } catch (error) {
    throw new Error(`${file} -> ${href}: ${error.message}`)
  }
}

function rewriteLinks(html, page, pages, indices) {
  return html.replace(ANCHOR, (tag, href) => {
    const link = localLink(href, page.sourceFile)
    if (!link) {
      return tag
    }
    const target = pages.get(link.file)
    const generated = target && existsSync(target.outFile)
    let fragment = link.fragment
    if (generated) {
      if (fragment) {
        if (!indices.has(target.outFile)) {
          const previous = readFileSync(target.outFile, 'utf8')
          const { ids, aliases } = indexHeadings(previous, readMarkdown(link.file).headings)
          indices.set(target.outFile, { ids, aliases })
        }
        const { ids, aliases } = indices.get(target.outFile)
        if (!ids.has(fragment)) {
          fragment = aliases.get(fragment.toLowerCase()) ?? fragment
        }
      }
      // htmlview 只给没有显式 target 的链接设置 _blank。
      tag = tag.replace(/\starget="[^"]*"/u, '').replace('<a ', '<a target="_self" ')
    }
    const dest = generated ? target.outFile : link.file
    let route = href.startsWith('#') ? '' : relativeUrl(page.outFile, dest)
    if (route && href.split(/[?#]/u)[0].endsWith('/') && !route.endsWith('/')) {
      route += '/'
    }
    const next = route + link.search + (fragment ? `#${encodeURIComponent(fragment)}` : '')
    return tag.replace(`href="${href}"`, () => `href="${escapeAttribute(next)}"`)
  })
}

function verifyLinks(pairs, outRoot, fullBuild) {
  const graph = new Map(pairs.map(({ outFile }) => [outFile, new Set()]))
  const anchors = new Map()
  const errors = []
  for (const { outFile } of pairs) {
    const html = readFileSync(outFile, 'utf8')
    for (const [, href] of html.matchAll(ANCHOR)) {
      const link = localLink(href, outFile)
      if (!link) {
        continue
      }
      const { file, fragment } = link
      if (graph.has(file)) {
        graph.get(outFile).add(file)
      }
      if (!existsSync(file)) {
        errors.push(`${outFile} -> ${href}: missing ${file}`)
      } else if (fragment && /\.(?:html|md)$/u.test(file)) {
        if (!anchors.has(file)) {
          anchors.set(file, file.endsWith('.md') ? readMarkdown(file).slugs : htmlIds(readFileSync(file, 'utf8')))
        }
        if (!anchors.get(file).has(fragment)) {
          errors.push(`${outFile} -> ${href}: missing #${fragment}`)
        }
      }
    }
  }
  if (fullBuild) {
    const root = path.join(outRoot, 'system-design.html')
    const reached = new Set([root])
    for (const file of reached) {
      for (const target of graph.get(file) ?? []) {
        reached.add(target)
      }
    }
    for (const file of graph.keys()) {
      if (!reached.has(file)) {
        errors.push(`${root} -> ${file}: unreachable`)
      }
    }
  }
  if (errors.length) {
    throw new Error(errors.join('\n'))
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

  const allSources = options.targets.length ? walkMarkdown(docsRoot) : sources
  const pages = new Map(allSources.map((sourceFile) => {
    const relative = path.relative(docsRoot, sourceFile)
    const outFile = path.join(outRoot, relative.replace(/\.md$/u, '.html'))
    return [sourceFile, { sourceFile, outFile }]
  }))
  const pairs = sources.map((source) => pages.get(source))
  const indices = new Map()
  const stagingRoot = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-docs-html-'))
  try {
    // 输入输出同目录，避免 htmlview 根据暂存目录中目标是否存在选择性改写相对路径。
    const inputFile = path.join(stagingRoot, 'source.md')
    const rendered = path.join(stagingRoot, 'source.html')
    for (const { sourceFile, outFile } of pairs) {
      const { text, headings } = readMarkdown(sourceFile)
      writeFileSync(inputFile, text)
      runHtmlview(htmlview, [
        'doc',
        'build',
        inputFile,
        '--out',
        rendered,
        '--type',
        options.type,
        '--theme',
        options.theme,
        '--lang',
        options.lang,
        '--force',
      ])
      const raw = readFileSync(rendered, 'utf8')
        .replaceAll(HASH_COMMENT_MARKER, '#')
        .replace(
          'name="htmlview:doc:source" content="source.md"',
          () => `name="htmlview:doc:source" content="${escapeAttribute(relativeUrl(outFile, sourceFile))}"`,
        )
      const { html, ids, aliases } = indexHeadings(raw, headings)
      indices.set(outFile, { ids, aliases })
      mkdirSync(path.dirname(outFile), { recursive: true })
      writeFileSync(outFile, html)
    }
    for (const page of pairs) {
      const html = readFileSync(page.outFile, 'utf8')
      writeFileSync(page.outFile, rewriteLinks(html, page, pages, indices))
    }
  } finally {
    rmSync(stagingRoot, { recursive: true, force: true })
  }

  verifyLinks(pairs, outRoot, pairs.length === pages.size)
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
