/**
 * 卡片配置校验失败。只携带字段路径；message 与异常都不包含输入值，
 * 组件据此渲染字段级 i18n 文案。
 */
export class EnvironmentConfigValidationError extends Error {
  readonly field: string

  constructor(field: string) {
    super(`Invalid ${field}`)
    this.name = 'EnvironmentConfigValidationError'
    this.field = field
  }
}

export function fail(field: string): never {
  throw new EnvironmentConfigValidationError(field)
}

// Java Character.isISOControl (C0 + C1) plus the JSON/JS line separators.
// eslint-disable-next-line no-control-regex
export const controls = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/

export function hasUnknownField(value: Record<string, unknown>, allowed: string[]): boolean {
  return Object.keys(value).some((key) => !allowed.includes(key))
}

export function validUnicode(value: string): boolean {
  // In Unicode mode a valid surrogate pair is a single code point outside this range.
  return !/[\uD800-\uDFFF]/u.test(value)
}

export function validSecretValue(value: string): boolean {
  return value.length > 0 && value.trim() === value && !/^[*•·●◦⁃\s-]+$/.test(value)
    && validUnicode(value) && new TextEncoder().encode(value).length <= 4096
}

export function nonblankText(value: unknown, field: string): string {
  if (typeof value !== 'string' || value.trim().length === 0 || controls.test(value)) fail(field)
  return value
}

const hostnamePattern =
  /^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*\.?$/
const portPattern = /^[0-9]{1,5}$/

/** 解析显式端口；保留原始 authority（含 :80 与 host 大小写），与 Java codec 一致。 */
function parsePort(value: string, field: string): number {
  if (!portPattern.test(value)) fail(field)
  const port = Number(value)
  if (port < 1 || port > 65535) fail(field)
  return port
}

function validateBracketedHost(host: string, field: string): void {
  if (!host.includes(':')) fail(field)
  let url: URL
  try {
    url = new URL(`http://[${host}]`)
  } catch {
    return fail(field)
  }
  if (!url.hostname.startsWith('[')) fail(field)
}

function validateHostname(host: string, field: string): void {
  if (!hostnamePattern.test(host)) fail(field)
  // WHATWG URL 会把 127.0.0.999 当作域名；Java URI.getHost 将其视为非法 IPv4，
  // 因此对纯数字点分 host 额外校验四段 0..255。
  if (host.includes('.') && /^[0-9.]+$/.test(host)) {
    const octets = host.split('.')
    if (
      octets.length !== 4 ||
      octets.some((octet) => !/^[0-9]{1,3}$/.test(octet) || Number(octet) > 255)
    ) {
      fail(field)
    }
  }
}

/** 严格解析 authority：拒绝空 userinfo、空端口和非法 host/port。 */
export function parseAuthority(value: string, field: string): number | null {
  if (value.length === 0 || value.includes('@')) fail(field)
  let host: string
  let portText: string | null = null
  let bracketed = false
  if (value.startsWith('[')) {
    const close = value.indexOf(']')
    if (close <= 1) fail(field)
    host = value.slice(1, close)
    bracketed = true
    const suffix = value.slice(close + 1)
    if (suffix !== '') {
      if (!suffix.startsWith(':')) fail(field)
      portText = suffix.slice(1)
    }
  } else {
    if (value.includes('[') || value.includes(']')) fail(field)
    const colon = value.indexOf(':')
    if (colon !== -1) {
      if (colon !== value.lastIndexOf(':')) fail(field)
      host = value.slice(0, colon)
      portText = value.slice(colon + 1)
    } else {
      host = value
    }
  }
  if (host.length === 0) fail(field)
  if (bracketed) validateBracketedHost(host, field)
  else validateHostname(host, field)
  return portText === null ? null : parsePort(portText, field)
}
