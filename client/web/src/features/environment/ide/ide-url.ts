interface IdeEntry {
  entryUrl: string
  ideOrigin: string
}

/** Only a bootstrap URL for this view on a separate, same-protocol origin is trusted. */
export function validateIdeEntryUrl(
  entryUrl: string | null | undefined,
  environmentId: string,
  viewId: string,
): IdeEntry {
  if (!entryUrl || typeof entryUrl !== 'string') {
    throw new Error('Initial IDE view did not return entry URL')
  }
  const parts = /^https?:\/\/[^/@?#]+(\/[^?#]*)\?/i.exec(entryUrl)
  if (!parts || /[\\\s#]/.test(entryUrl)) {
    throw new Error('Invalid IDE entry URL: expected an absolute bootstrap URL without userinfo or fragment')
  }
  let parsed: URL
  try {
    parsed = new URL(entryUrl)
  } catch {
    throw new Error('Invalid IDE entry URL: invalid URL')
  }
  if (parsed.protocol !== window.location.protocol || parsed.origin === window.location.origin) {
    throw new Error('Invalid IDE entry URL: expected a separate origin with the Studio protocol')
  }
  const path = `/ide/${environmentId}/${viewId}/__ide/bootstrap`
  if (
    parts[1] !== path || parsed.pathname !== path
    || parsed.searchParams.size !== 1 || !parsed.searchParams.get('token')
  ) {
    throw new Error('Invalid IDE entry URL: invalid view bootstrap')
  }
  return { entryUrl: parsed.href, ideOrigin: parsed.origin }
}

/** Derive the session endpoint from the validated bootstrap URL, omitting its token. */
export function ideSessionUrl({ entryUrl, ideOrigin }: IdeEntry): string {
  const { pathname } = new URL(entryUrl)
  return `${ideOrigin}${pathname.replace(/\/bootstrap$/, '/session')}`
}
