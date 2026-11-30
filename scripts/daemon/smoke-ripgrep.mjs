// Run from a copy in the extracted code-server lib/vscode so bare imports resolve as they do in the IDE.
import { execFileSync } from 'node:child_process'
import { realpathSync, statSync } from 'node:fs'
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
