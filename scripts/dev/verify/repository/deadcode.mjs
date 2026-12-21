import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

// encoding/json invokes this method through reflection, invisible to RTA.
export function unexpectedFindings(output) {
  return output.split(/\r?\n/u).filter(line => line.trim() &&
    !/^internal\/lsp\/protocol\.go:\d+:\d+: unreachable func: SymbolKind\.UnmarshalJSON$/u.test(line))
}
if (process.argv[1] === fileURLToPath(import.meta.url)) {
  for (const GOOS of ['linux', 'darwin', 'windows']) {
    const result = spawnSync(process.env.DEADCODE_BIN || 'go', process.env.DEADCODE_BIN ? ['./...'] :
      ['run', 'golang.org/x/tools/cmd/deadcode@v0.52.0', './...'], {
      cwd: new URL('../../../../environment/', import.meta.url),
      env: { ...process.env, GOOS, CGO_ENABLED: '0' }, encoding: 'utf8',
    })
    if (result.error || result.status !== 0 || unexpectedFindings(result.stdout).length) {
      console.error(GOOS, result.error || result.stderr, result.stdout)
      process.exitCode = 1
    }
  }
}
