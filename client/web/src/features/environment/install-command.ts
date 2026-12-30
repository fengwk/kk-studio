import { url } from '@/shared/api/client'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import {
  DAEMON_OPERATING_SYSTEM_VALUES,
  type DaemonOperatingSystem,
} from '@/shared/api/generated/contracts'

/** 安装命令参数校验失败。只携带字段路径，不包含命令注入内容。 */
class InstallCommandError extends Error {
  readonly field: string

  constructor(field: string) {
    super(`Invalid ${field}`)
    this.name = 'InstallCommandError'
    this.field = field
  }
}

function fail(field: string): never {
  throw new InstallCommandError(field)
}

// Java Character.isISOControl (C0 + C1) plus the JSON/JS line separators.
// eslint-disable-next-line no-control-regex
const controls = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/

/**
 * 可安装的宿主系统：Daemon 还能运行在 WSL，但没有独立的安装/卸载脚本；
 * 安装入口只服务生成值中除 WSL 以外的系统。
 */
export type InstallOperatingSystem = Exclude<DaemonOperatingSystem, 'wsl'>
export const INSTALL_OPERATING_SYSTEMS: readonly InstallOperatingSystem[] =
  DAEMON_OPERATING_SYSTEM_VALUES.filter(
    (operatingSystem): operatingSystem is InstallOperatingSystem => operatingSystem !== 'wsl',
  )

function isInstallOperatingSystem(value: unknown): value is InstallOperatingSystem {
  return (INSTALL_OPERATING_SYSTEMS as readonly unknown[]).includes(value)
}

export function detectInstallOS(platform: string): InstallOperatingSystem {
  return /win/i.test(platform) ? 'windows' : /mac/i.test(platform) ? 'macos' : 'linux'
}

function nonblankText(value: unknown, field: string): string {
  if (typeof value !== 'string' || value.trim().length === 0 || controls.test(value)) fail(field)
  return value
}

/** bash `$'...'` 与 PowerShell 单引号，都把已编码 URL 当作字面量。 */
const sh = (value: string) => `$'${value.replaceAll('\\', '\\\\').replaceAll("'", "\\'")}'`
// PowerShell also treats typographic single quotes as string delimiters.
const ps = (value: string) => `'${value.replaceAll(/['\u2018-\u201b]/g, '$&$&')}'`

/** 严格 origin：无 userinfo、path、query、fragment。 */
function downloadOrigin(value: string): string {
  const raw = nonblankText(value, 'downloadOrigin')
  if (/[\s\\]/.test(raw) || [...raw].some((char) => char.codePointAt(0)! > 0x7e)) {
    fail('downloadOrigin')
  }
  let url: URL
  try {
    url = new URL(raw)
  } catch {
    return fail('downloadOrigin')
  }
  if (
    url.origin !== raw ||
    (url.protocol !== 'http:' && url.protocol !== 'https:') ||
    url.username !== '' ||
    url.password !== '' ||
    url.port === '0'
  ) {
    fail('downloadOrigin')
  }
  return url.origin
}

function scriptUrl(originValue: string, path: string): string {
  return `${downloadOrigin(originValue)}${path}`
}

/** 一行：curl 失败或远端脚本失败都返回非零。 */
function unixCommand(url: string, selector: string): string {
  return `(set -o pipefail; curl -fsSL ${sh(url)} | bash -s -- --env ${sh(selector)})`
}

/** 一行：下载前关闭调试输出；变量与错误策略在局部作用域隔离。 */
function windowsCommand(url: string, selector: string): string {
  const quoted = ps(url)
  return `& { Set-PSDebug -Off; $ErrorActionPreference='Stop'; $script = (Invoke-WebRequest -UseBasicParsing -ErrorAction Stop -Uri ${quoted}).Content; if ([string]::IsNullOrEmpty($script)) { throw 'Empty installer' }; & ([scriptblock]::Create($script)) -Env ${ps(selector)} }`
}

/** 安装命令只通过环境变量向下载脚本传递绑定码，不把它放入 URL。 */
export function generateInstallCommand(
  origin: string,
  deploymentId: string,
  environmentId: string,
  os: InstallOperatingSystem,
  bindCode: string,
): string {
  if (!isCanonicalUuid(deploymentId)) fail('deploymentId')
  if (!isCanonicalPositiveSigned64(environmentId)) fail('environmentId')
  const selector = `${deploymentId}.${environmentId}`
  nonblankText(bindCode, 'bindCode')
  if (/\s/.test(bindCode)) {
    fail('bindCode')
  }
  if (!isInstallOperatingSystem(os)) fail('operatingSystem')
  const downloadUrl = scriptUrl(
    origin,
    url('GET /api/platform/environments/{environmentId}/install-script', {
      path: { environmentId },
      query: { os },
    }),
  )
  if (os === 'windows') {
    const quoted = ps(downloadUrl)
    return `& { Set-PSDebug -Off; $ErrorActionPreference='Stop'; $env:KK_STUDIO_BIND_CODE=${ps(bindCode)}; try { $script = (Invoke-WebRequest -UseBasicParsing -ErrorAction Stop -Uri ${quoted}).Content; if ([string]::IsNullOrEmpty($script)) { throw 'Empty installer' }; & ([scriptblock]::Create($script)) -Env ${ps(selector)} } finally { Remove-Item Env:KK_STUDIO_BIND_CODE -ErrorAction SilentlyContinue } }`
  }
  return `(set -o pipefail; curl -fsSL ${sh(downloadUrl)} | KK_STUDIO_BIND_CODE=${sh(bindCode)} bash -s -- --env ${sh(selector)})`
}

/** 卸载命令只定位当前卡片与目标 OS；不读取、不携带任何凭据。 */
export function generateUninstallCommand(
  origin: string,
  deploymentId: string,
  environmentId: string,
  os: InstallOperatingSystem,
  deleteCardData = false,
): string {
  if (!isCanonicalUuid(deploymentId)) fail('deploymentId')
  if (!isCanonicalPositiveSigned64(environmentId)) fail('environmentId')
  const selector = `${deploymentId}.${environmentId}`
  if (!isInstallOperatingSystem(os)) fail('operatingSystem')
  const downloadUrl = scriptUrl(
    origin,
    url('GET /api/platform/environments/{environmentId}/uninstall-script', {
      path: { environmentId },
      query: deleteCardData ? { os, deleteCardData: true } : { os },
    }),
  )
  return os === 'windows' ? windowsCommand(downloadUrl, selector) : unixCommand(downloadUrl, selector)
}
