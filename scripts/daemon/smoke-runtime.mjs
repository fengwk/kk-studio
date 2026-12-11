// Run from a copy in the extracted code-server lib/vscode so bare imports resolve as they do in the IDE.
import { execFileSync } from 'node:child_process'
import { readFileSync, realpathSync, statSync, writeFileSync } from 'node:fs'
import { isAbsolute, relative, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const runtimeRoot = realpathSync(new URL('../../', import.meta.url))

function requireRuntimeFile(file, label) {
  const resolved = realpathSync(file)
  const location = relative(runtimeRoot, resolved)
  if (location === '..' || location.startsWith(`..${sep}`) || isAbsolute(location) || !statSync(resolved).isFile()) {
    throw new Error(`${label} is not a file inside the bundled code-server runtime: ${resolved}`)
  }
  return resolved
}

const ripgrep = '@vscode/ripgrep-universal'
requireRuntimeFile(fileURLToPath(import.meta.resolve(ripgrep)), ripgrep)
const { rgPath } = await import(ripgrep)
const binary = requireRuntimeFile(rgPath, 'rgPath')
const version = execFileSync(binary, ['--version'], { cwd: new URL('.', import.meta.url), encoding: 'utf8' })
if (!/^ripgrep \d/.test(version)) {
  throw new Error(`unexpected ripgrep --version output: ${version}`)
}
console.log(version.split(/\r?\n/, 1)[0])

function readPackagedText(path) {
  return readFileSync(requireRuntimeFile(new URL(path, import.meta.url), path), 'utf8')
}

const themeName = 'KK Studio Dark'
const themeRoot = 'extensions/theme-defaults'
const themePath = './themes/kk-studio-dark.json'
const themes = JSON.parse(readPackagedText(`${themeRoot}/package.json`))?.contributes?.themes
const managedThemes = Array.isArray(themes) ? themes.filter((theme) => theme?.id === themeName) : []
const [contribution] = managedThemes
if (managedThemes.length !== 1 || contribution.label !== themeName ||
    contribution.uiTheme !== 'vs-dark' || contribution.path !== themePath) {
  throw new Error(`expected exactly one native ${themeName} contribution for ${themePath}`)
}
const theme = JSON.parse(readPackagedText(`${themeRoot}/${themePath}`))
const background = theme?.colors?.['editor.background']
if (theme?.name !== themeName || theme.type !== 'dark' ||
    typeof background !== 'string' || !/^#[0-9a-f]{6}$/i.test(background) ||
    !Array.isArray(theme.tokenColors) || theme.tokenColors.length === 0) {
  throw new Error(`invalid native ${themeName} theme content`)
}

// Run the same bundled Node + entry point as the Daemon, without reading the host's code-server config.
const config = new URL('../../.kk-studio-smoke-config.yaml', import.meta.url)
writeFileSync(config, '{}\n', { flag: 'wx', mode: 0o600 })
const entry = requireRuntimeFile(new URL('../../out/node/entry.js', import.meta.url), 'code-server entry point')
const release = JSON.parse(readFileSync(new URL('../../../../runtime-manifest.json', import.meta.url), 'utf8'))
const reported = JSON.parse(execFileSync(process.execPath, [entry, '--config', fileURLToPath(config), '--version', '--json'], {
  encoding: 'utf8', timeout: 15_000,
}))
if (typeof release.codeServerVersion !== 'string' || reported.codeServer !== release.codeServerVersion) {
  throw new Error('bundled code-server version does not match the runtime manifest')
}
console.log('native managed code-server theme content ok')
