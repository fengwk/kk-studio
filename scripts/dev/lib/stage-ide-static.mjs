import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createReadStream, createWriteStream } from 'node:fs'
import { copyFile, lstat, mkdir, mkdtemp, readdir, readFile, rename, rm } from 'node:fs/promises'
import { dirname, extname, join, resolve } from 'node:path'
import { pipeline } from 'node:stream/promises'
import { fileURLToPath } from 'node:url'

const manifestPath = new URL('../../../environment/runtime-manifest.json', import.meta.url)
const platforms = ['linux-amd64', 'linux-arm64', 'macos-amd64', 'macos-arm64', 'windows-amd64']
const official = 'https://github.com/fengwk/code-server/releases/download'
const workbench = 'out/vs/code/browser/workbench'
const required = [`${workbench}/workbench.js`, `${workbench}/workbench.css`, 'out/nls.messages.js']
const vs = 'out/vs'
const media = 'out/media'
const webview = `${vs}/workbench/contrib/webview/browser/pre`
const terminalScripts = `${vs}/workbench/contrib/terminal/common/scripts`
const resourceFiles = ['favicon.ico', 'code-192.png', 'code-512.png'].map(name => `resources/server/${name}`)

// Runtime browser imports in VS Code (amdX, language detection, TextMate, tree-sitter,
// editor, terminal, telemetry and KaTeX). Restrict to payload subtrees, not host packages.
const browserModules = [
  '@microsoft/1ds-core-js/bundle', '@microsoft/1ds-post-js/bundle',
  '@vscode/diff/dist', '@vscode/editor-view/dist', '@vscode/iconv-lite-umd/lib',
  '@vscode/tree-sitter-wasm/wasm', '@vscode/vscode-languagedetection/dist', '@vscode/vscode-languagedetection/model',
  ...['xterm', 'addon-clipboard', 'addon-image', 'addon-ligatures', 'addon-progress',
    'addon-search', 'addon-serialize', 'addon-unicode11', 'addon-webgl'].map(name => `@xterm/${name}/lib`),
  'jschardet/dist', 'katex/dist', 'tas-client/dist', 'vscode-oniguruma/release',
  'vscode-regexp-languagedetection', 'vscode-textmate/release', 'vsda/rust/web',
].map(name => `node_modules/${name}`)
const browserFile = /\.(?:js|mjs|css|wasm|html|json|svg|png|jpe?g|webp|gif|ico|woff2?|ttf|otf|mp3|wav|scm|md|txt|bin)$/i

async function sha256(file) {
  const hash = createHash('sha256')
  for await (const bytes of createReadStream(file)) hash.update(bytes)
  return hash.digest('hex')
}

function isViewOrHostPath(path) {
  return [webview, terminalScripts, `${vs}/workbench/contrib/externalTerminal`].some(
    excluded => path === excluded || path.startsWith(`${excluded}/`),
  ) || path.split('/').includes('node') || /^out\/vs\/code\/browser\/workbench\/(?:callback|workbench(?:-dev)?)\.html$/.test(path)
}

async function lstatIfPresent(file) {
  try {
    return await lstat(file)
  } catch (error) {
    if (error.code !== 'ENOENT') throw error
    return undefined
  }
}

async function inventory(root) {
  const hashes = new Map()
  async function visit(relative) {
    const parts = relative.split('/')
    if (isViewOrHostPath(relative) || parts.slice(1).includes('node_modules')) return
    const file = join(root, relative)
    const info = await lstatIfPresent(file)
    if (!info) return
    if (info.isDirectory()) {
      for (const name of (await readdir(file)).sort()) await visit(`${relative}/${name}`)
    } else if (!info.isFile() || /\.(?:node|dll|exe|so|dylib)$/i.test(extname(relative))) {
      throw new Error(`Forbidden core asset: ${relative}`)
    } else if (browserFile.test(relative)) {
      if (!info.size && required.includes(relative)) throw new Error(`Empty required core asset: ${relative}`)
      hashes.set(relative, await sha256(file))
    }
  }
  for (const relative of ['out/nls.messages.js', vs, media, ...resourceFiles, ...browserModules]) {
    // An allowed subtree must not be reached through a host symlink either.
    let parent = dirname(relative)
    while (parent !== '.') {
      const info = await lstatIfPresent(join(root, parent))
      if (info && !info.isDirectory()) throw new Error(`Forbidden core ancestor: ${parent}`)
      parent = dirname(parent)
    }
    await visit(relative)
  }
  for (const relative of required) {
    if (!hashes.has(relative)) throw new Error(`Missing required core asset: ${relative}`)
  }
  return new Map([...hashes].sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0))
}

export async function stageIdeStatic(manifest, output, archiveDirectory) {
  const { codeServerVersion: version, codeServer } = manifest
  if (!/^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?$/.test(version)) {
    throw new Error('Invalid codeServerVersion')
  }
  if (Object.keys(codeServer ?? {}).sort().join() !== platforms.join()) throw new Error('Expected exactly five code-server platforms')
  const releases = platforms.map(platform => {
    const name = `code-server-${version}-${platform}`
    const { url, sha256: digest } = codeServer[platform]
    if (url !== `${official}/v${version}/${name}.tar.gz` || !/^[0-9a-f]{64}$/.test(digest)) {
      throw new Error(`Invalid official archive entry: ${platform}`)
    }
    return { platform, name, url, digest }
  })

  output = resolve(output)
  await mkdir(dirname(output), { recursive: true })
  const staging = await mkdtemp(join(dirname(output), '.ide-static-'))
  const next = join(staging, 'core')
  const destination = join(next, version, 'lib/vscode')
  try {
    // Verify all five compressed archives before opening any member, including offline inputs.
    for (const { platform, name, url, digest } of releases) {
      const local = join(staging, `${name}.tar.gz`)
      if (archiveDirectory) {
        await copyFile(join(archiveDirectory, `${name}.tar.gz`), local)
      } else {
        const response = await fetch(url)
        if (!response.ok) throw new Error(`Download failed for ${platform}: HTTP ${response.status}`)
        await pipeline(response.body, createWriteStream(local))
      }
      if (await sha256(local) !== digest) throw new Error(`SHA-256 mismatch: ${platform}`)
    }

    let reference
    for (const { platform, name } of releases) {
      // The digest authenticates the official archive. Extract in private scratch space;
      // only regular files in the browser inventory may leave it.
      execFileSync('tar', ['-xzf', join(staging, `${name}.tar.gz`), '--no-same-owner', '-C', staging], { stdio: 'inherit' })
      const root = join(staging, name, 'lib/vscode')
      for (const directory of [name, `${name}/lib`, `${name}/lib/vscode`]) {
        if (!(await lstat(join(staging, directory))).isDirectory()) throw new Error(`Invalid core root: ${directory}`)
      }
      const current = await inventory(root)
      if (!reference) {
        for (const relative of current.keys()) {
          const file = join(destination, relative)
          await mkdir(dirname(file), { recursive: true })
          await copyFile(join(root, relative), file)
        }
        reference = current
      } else {
        for (const relative of new Set([...reference.keys(), ...current.keys()])) {
          if (reference.get(relative) !== current.get(relative)) {
            throw new Error(`Core asset differs: ${platform}: ${relative}`)
          }
        }
      }
      await rm(join(staging, name), { recursive: true })
    }
    await rm(output, { recursive: true, force: true })
    await rename(next, output)
  } finally {
    await rm(staging, { recursive: true, force: true })
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [output = process.env.KK_STUDIO_IDE_STATIC_OUTPUT, archiveDirectory] = process.argv.slice(2)
  if (!output || process.argv.length > 4) throw new Error('Usage: stage-ide-static.mjs OUTPUT [OFFICIAL_ARCHIVE_DIRECTORY]')
  await stageIdeStatic(JSON.parse(await readFile(manifestPath, 'utf8')), output, archiveDirectory)
}
