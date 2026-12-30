const deploymentId = 'abc00000-0000-4000-8000-000000000001'
import { describe, expect, it } from 'vitest'
import { mkdtempSync, writeFileSync, readFileSync, existsSync, rmSync, readdirSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'
import { url } from '@/shared/api/client'
import {
  detectInstallOS,
  generateInstallCommand,
  generateUninstallCommand,
} from './install-command'

const origin = 'https://studio.example.com'
const environmentId = '9007199254740993'
const bindCode = "code-\\'$(echo)"

function installScriptUrl(os: 'linux' | 'macos' | 'windows', id = environmentId) {
  return `${origin}${url('GET /api/platform/environments/{environmentId}/install-script' as never, {
    path: { environmentId: id },
    query: { os },
  } as never)}`
}

function uninstallScriptUrl(os: 'linux' | 'macos' | 'windows', id = environmentId) {
  return `${origin}${url('GET /api/platform/environments/{environmentId}/uninstall-script' as never, {
    path: { environmentId: id },
    query: { os },
  } as never)}`
}

/** 用假 curl 执行实际粘贴的一行命令，记录请求 URL 并回放远端脚本。 */
function execute(command: string, script: string, exit = 0) {
  const dir = mkdtempSync(join(tmpdir(), 'kk-command-'))
  const requested = join(dir, 'requested.txt')
  const body = join(dir, 'body.sh')
  writeFileSync(body, script)
  writeFileSync(
    join(dir, 'curl'),
    `#!/bin/bash
set -euo pipefail
url=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    -o|-f|-s|-S|-L) shift ;;
    -fsSL) shift ;;
    *) url="$1"; shift ;;
  esac
done
printf '%s' "$url" > "$REQUESTED"
cat "$FIXTURE"
exit ${exit}
`,
    { mode: 0o700 },
  )
  try {
    const run = spawnSync('bash', [], { input: command,
      encoding: 'utf8', cwd: dir,
      env: {
        ...process.env, PATH: `${dir}:${process.env.PATH}`, REQUESTED: requested, FIXTURE: body,
      },
    })
    const url = existsSync(requested) ? readFileSync(requested, 'utf8') : ''
    expect(existsSync(join(dir, 'NEVER'))).toBe(false)
    return { run, url, dir }
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
}

describe('install command', () => {
  it.skipIf(process.platform === 'win32').each(['linux', 'macos'] as const)(
    'runs a one-line %s install that fetches the encoded environment URL with the target OS and executes the remote script',
    os => {
      const command = generateInstallCommand(origin, deploymentId, environmentId, os, bindCode)
      const expected = installScriptUrl(os)
      expect(command).toBe(`(set -o pipefail; curl -fsSL $'${expected.replaceAll("'", "\\'")}' | KK_STUDIO_BIND_CODE=$'${bindCode.replaceAll('\\', '\\\\').replaceAll("'", "\\'")}' bash -s -- --env $'${deploymentId}.${environmentId}')`)
      expect(command).not.toContain('\n')
      expect(command).not.toContain('code=')
      expect(command).toContain('os=')
      const { run, url: fetched } = execute(command, 'printf "%s" "$KK_STUDIO_BIND_CODE"\n')
      expect(run.status).toBe(0)
      expect(run.stdout).toBe(bindCode)
      expect(fetched).toBe(expected)
      expect(existsSync(join(process.cwd(), 'NEVER'))).toBe(false)
    },
  )

  it.skipIf(process.platform === 'win32')(
    'returns the remote script status and does not treat a curl failure as success',
    () => {
      const command = generateInstallCommand(origin, deploymentId, environmentId, 'linux', bindCode)
      const failed = execute(command, 'echo ran; exit 17\n')
      expect(failed.run.status).toBe(17)
      expect(failed.run.stdout).toContain('ran')

      const dir = mkdtempSync(join(tmpdir(), 'kk-download-failure-'))
      try {
        writeFileSync(join(dir, 'curl'), '#!/bin/bash\nexit 8\n', { mode: 0o700 })
        const run = spawnSync('bash', [], { input: command,
          encoding: 'utf8', cwd: dir,
          env: { ...process.env, PATH: `${dir}:${process.env.PATH}` },
        })
        expect(run.status).toBe(8)
        expect(readdirSync(dir)).toEqual(['curl'])
        expect(run.stdout + run.stderr).not.toContain('token')
      } finally {
        rmSync(dir, { recursive: true, force: true })
      }
    },
  )

  it.skipIf(process.platform === 'win32').each(['linux', 'macos'] as const)(
    'runs a one-line %s uninstall that locates this card and the chosen OS',
    os => {
      const command = generateUninstallCommand(origin, deploymentId, environmentId, os)
      const expected = uninstallScriptUrl(os)
      expect(command).toBe(`(set -o pipefail; curl -fsSL $'${expected.replaceAll("'", "\\'")}' | bash -s -- --env $'${deploymentId}.${environmentId}')`)
      const { run, url: fetched } = execute(command, 'echo uninstalled\n')
      expect(run.status).toBe(0)
      expect(fetched).toBe(expected)

      const purge = generateUninstallCommand(origin, deploymentId, environmentId, os, true)
      const expectedPurge = `${origin}${url('GET /api/platform/environments/{environmentId}/uninstall-script', {
        path: { environmentId },
        query: { os, deleteCardData: true },
      })}`
      expect(purge).toBe(`(set -o pipefail; curl -fsSL $'${expectedPurge.replaceAll("'", "\\'")}' | bash -s -- --env $'${deploymentId}.${environmentId}')`)
    },
  )

  it('quotes the Windows download and scopes the binding code to installation', () => {
    const command = generateInstallCommand(origin, deploymentId, environmentId, 'windows', "code-'’$(echo)")
    const expected = installScriptUrl('windows').replaceAll("'", "''")
    expect(command).not.toContain('\n')
    expect(command.startsWith('& { Set-PSDebug -Off; ')).toBe(true)
    expect(command.endsWith(' }')).toBe(true)
    expect(command).toContain('Invoke-WebRequest -UseBasicParsing')
    expect(command).toContain('-ErrorAction Stop')
    expect(command).toContain(`[scriptblock]::Create($script)) -Env '${deploymentId}.${environmentId}'`)
    expect(command).toContain(`'${expected}'`)
    expect(command).toContain("$env:KK_STUDIO_BIND_CODE='code-''’’$(echo)'; try {")
    expect(command).toContain('finally { Remove-Item Env:KK_STUDIO_BIND_CODE -ErrorAction SilentlyContinue }')
    expect(command.indexOf('$env:KK_STUDIO_BIND_CODE=')).toBeLessThan(command.indexOf('Invoke-WebRequest'))
    expect(command.indexOf('Invoke-WebRequest')).toBeLessThan(command.indexOf('finally'))
    const uninstall = generateUninstallCommand(origin, deploymentId, environmentId, 'windows')
    expect(uninstall).toContain(`'${uninstallScriptUrl('windows').replaceAll("'", "''")}'`)
    expect(uninstall).toContain(`-Env '${deploymentId}.${environmentId}'`)
    expect(uninstall).not.toContain('code=')
  })

  it('detects defaults from the browser platform', () => {
    expect(['Win32', 'MacIntel', 'Linux'].map(detectInstallOS)).toEqual(['windows', 'macos', 'linux'])
  })

  it('bounds and validates identifiers and rejects control or origin injection', () => {
    expect(() => generateInstallCommand(origin, deploymentId, "x\n$(touch NEVER)", 'linux', bindCode))
      .toThrow('environmentId')
    expect(() => generateInstallCommand(origin, deploymentId, environmentId, 'linux', bindCode)).not.toThrow()
    expect(() => generateInstallCommand('https://evil.example/path', deploymentId, environmentId, 'linux', bindCode))
      .toThrow('downloadOrigin')
    expect(() => generateInstallCommand('https://user:pass@studio.example.com', deploymentId, environmentId, 'linux', bindCode))
      .toThrow('downloadOrigin')
    expect(() => generateInstallCommand(origin, deploymentId, environmentId, 'wrong' as 'linux', bindCode)).toThrow('operatingSystem')
    expect(() => generateUninstallCommand(origin, deploymentId, environmentId, 'wrong' as 'linux')).toThrow('operatingSystem')
    expect(() => generateUninstallCommand(origin, deploymentId, '', 'linux')).toThrow('environmentId')
    expect(() => generateInstallCommand(origin, deploymentId.toUpperCase(), environmentId, 'linux', bindCode)).toThrow('deploymentId')
    expect(() => generateUninstallCommand(origin, '', environmentId, 'windows')).toThrow('deploymentId')
    for (const invalid of ["a'$(touch NEVER)b", '0', '01', '+1', '1 ', '9223372036854775808', deploymentId]) {
      expect(() => generateInstallCommand(origin, deploymentId, invalid, 'linux', bindCode)).toThrow('environmentId')
      expect(() => generateUninstallCommand(origin, deploymentId, invalid, 'windows')).toThrow('environmentId')
    }
    for (const invalidCode of ['', '   ', 'contains space', 'line\nbreak', 'nul\u0000']) {
      expect(() => generateInstallCommand(origin, deploymentId, environmentId, 'linux', invalidCode)).toThrow('bindCode')
    }
    expect(generateInstallCommand(origin, deploymentId, environmentId, 'linux', bindCode))
      .toBe(generateInstallCommand(origin, deploymentId, environmentId, 'linux', bindCode))
  })
})
