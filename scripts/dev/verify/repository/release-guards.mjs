import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import path from 'node:path'

function files(root, dir) {
  const absolute = path.join(root, dir)
  if (!existsSync(absolute)) return []
  return readdirSync(absolute, { withFileTypes: true }).flatMap(entry => {
    if (['node_modules', '.git', 'target', 'dist', 'build'].includes(entry.name)) return []
    const name = path.join(dir, entry.name)
    return statSync(path.join(root, name)).isDirectory() ? files(root, name) : [name]
  })
}
export function releaseGuards(root, manual) {
  const errors = []
  const read = file => readFileSync(path.join(root, file), 'utf8')
  const tests = ['server', 'client', 'environment'].flatMap(dir => files(root, dir))
    .filter(file => /(?:Test\.java|(?:test|spec).*\.(?:go|[cm]?[jt]sx?))$/u.test(file))
  // Only scripts reachable by a literal path from workflow/action text count.
  let ci = files(root, '.github').filter(file => /\.ya?ml$/u.test(file)).map(read).join('\n')
  const visited = new Set()
  for (;;) {
    const refs = [...ci.matchAll(/scripts\/[\w./-]+\.(?:sh|mjs|py)/gu)].map(match => match[0])
      .filter(file => !visited.has(file) && existsSync(path.join(root, file)))
    if (!refs.length) break
    for (const file of refs) { visited.add(file); ci += '\n' + read(file) }
  }
  const setters = ci + '\n' + tests.map(read).join('\n')
  for (const file of tests) {
    const text = read(file)
    const gates = [...text.matchAll(/@(?:Enabled|Disabled)If(?:EnvironmentVariable|SystemProperty)\s*\([^)]*?\bnamed\s*=\s*"([^"]+)"/gu)]
    // Resolve simple local aliases (const peer = process.env.X, String peer = System.getenv("X")).
    const reads = [...text.matchAll(/(?:process\.env\.([A-Z][A-Z0-9_]*)|(?:System\.(?:getenv|getProperty)|os\.Getenv)\("([^"]+)"\))/gu)]
    for (const m of reads) {
      const key = m[1] || m[2]
      if (['os.name', 'user.name', 'java.home', 'java.class.path', 'ProgramFiles'].includes(key)) continue
      const before = text.slice(Math.max(0, m.index - 120), m.index)
      const after = text.slice(m.index + m[0].length, m.index + m[0].length + 160)
      const alias = before.match(/(?:const|let|String)\s+(\w+)\s*=\s*$/u)?.[1]
      if (/(?:skipIf|runIf|assumeTrue|assumeFalse)\([^;{}]*$/u.test(before) ||
          (m[0].startsWith('os.Getenv') && /^[^{]*\{\s*t\.Skip/u.test(after)) ||
          (alias && new RegExp(`(?:skipIf|runIf|assumeTrue|assumeFalse)\\([^;{}]*\\b${alias}\\b`, 'u').test(text))) gates.push([m[0], key])
    }
    for (const [, key] of gates) {
      if (manual[key]) continue
      const escaped = key.replace(/[.*+?^${}()|[\]\\]/gu, '\\$&')
      // Declarations/reads alone never enable a gate: require an assignment or child-env setter.
      const assignment = new RegExp(`(?:\\b${escaped}\\s*[:=]\\s*[^=\\s]|-D${escaped}=|(?:put|setProperty|Setenv)\\(\\s*"${escaped}"\\s*,|["']${escaped}=[^"']|process\\.env\\.${escaped}\\s*=(?!=))`, 'u')
      if (!assignment.test(setters)) errors.push(`${file}: test gate ${key} has no CI or child-process assignment`)
    }
  }
  const java = 'server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java'
  if (existsSync(path.join(root, java))) {
    const version = read(java).match(/PROTOCOL_VERSION\s*=\s*(\d+)/u)?.[1]
    const go = 'environment/internal/protocol/codec.go'
    if (existsSync(path.join(root, go)) && read(go).match(/ControlProtocolVersion\s*=\s*(\d+)/u)?.[1] !== version) errors.push('control protocol: Java/Go versions differ')
    for (const file of files(root, 'docs').filter(file => /\.md$/u.test(file))) {
      for (const match of read(file).matchAll(/(?:控制协议版本[^\n\d]{0,16}|REGISTER\([^\n)]*?\bv|protocolVersion\s*[:=]\s*)(\d+)/gu)) {
        if (match[1] !== version) errors.push(`${file}: control protocol version ${match[1]} differs from ${version}`)
      }
    }
  }
  return errors
}
