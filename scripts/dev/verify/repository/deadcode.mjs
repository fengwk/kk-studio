import { spawnSync } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// encoding/json invokes this method through reflection, invisible to RTA.
export function unexpectedFindings(output) {
  return output.split(/\r?\n/u).filter(line => line.trim() &&
    !/^internal\/lsp\/protocol\.go:\d+:\d+: unreachable func: SymbolKind\.UnmarshalJSON$/u.test(line))
}

export function runDeadcode(run = spawnSync, env = process.env) {
  const binDir = mkdtempSync(path.join(tmpdir(), 'kk-deadcode-'))
  const cwd = new URL('../../../../environment/', import.meta.url)
  try {
    // Build the analyzer for the host, not the OS whose source it will analyze.
    const hostEnv = { ...env, GOBIN: binDir, CGO_ENABLED: '0' }
    delete hostEnv.GOOS
    delete hostEnv.GOARCH
    const install = run('go', ['install', 'golang.org/x/tools/cmd/deadcode@v0.52.0'], {
      cwd, env: hostEnv, encoding: 'utf8',
    })
    if (install.error || install.status !== 0) {
      console.error('Install deadcode', install.error || install.stderr, install.stdout)
      return 1
    }
    const binary = path.join(binDir, process.platform === 'win32' ? 'deadcode.exe' : 'deadcode')
    let status = 0
    for (const GOOS of ['linux', 'darwin', 'windows']) {
      const result = run(binary, ['./...'], {
        cwd, env: { ...env, GOOS, CGO_ENABLED: '0' }, encoding: 'utf8',
      })
      if (result.error || result.status !== 0 || unexpectedFindings(result.stdout).length) {
        console.error(GOOS, result.error || result.stderr, result.stdout)
        status = 1
      }
    }
    return status
  } finally {
    rmSync(binDir, { recursive: true, force: true })
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  process.exitCode = runDeadcode()
}
