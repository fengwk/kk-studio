/** Origins accepted by daemon binding; remote HTTP pages must not provide daemon commands. */
export function isTrustedDaemonOrigin(origin: string): boolean {
  let url: URL
  try {
    url = new URL(origin)
  } catch {
    return false
  }

  const authority = /^https?:\/\/([^/?#\\]+)\/?$/iu.exec(origin)?.[1]
  if (!authority || /[@%\s]/u.test(authority) || authority.endsWith(':') || url.port === '0') return false
  if (url.protocol === 'https:') return true

  const hostname = url.hostname
  // URL normalizes IPv6, but Go does not accept shortened or non-decimal IPv4.
  return hostname === 'localhost' || hostname === '[::1]' ||
    /^\[::ffff:7f[\da-f]{2}:[\da-f]{1,4}\]$/u.test(hostname) ||
    (/^127(?:\.\d{1,3}){3}$/u.test(hostname) && authority.split(':')[0] === hostname)
}

/** A safe same-host URL for binding when Studio itself runs on the daemon host. */
export function studioHostOrigin(pagePort: string): string {
  return `http://localhost${pagePort === '' || pagePort === '80' ? '' : `:${pagePort}`}`
}
