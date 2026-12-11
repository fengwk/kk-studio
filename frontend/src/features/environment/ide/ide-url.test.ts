import { describe, expect, it } from 'vitest'
import { ideSessionUrl, validateIdeEntryUrl } from '@/features/environment/ide/ide-url'

const ENVIRONMENT_ID = 'a1000000-0000-4000-8000-000000000001'
const VIEW_ID = 'c1000000-0000-4000-8000-000000000001'
const BOOTSTRAP_PATH = `/ide/${ENVIRONMENT_ID}/${VIEW_ID}/__ide/bootstrap`
const studioProtocol = new URL(window.location.origin).protocol
const IDE_ORIGIN = `${studioProtocol}//ide.example.test:8443`
const ENTRY_URL = `${IDE_ORIGIN}${BOOTSTRAP_PATH}?token=entry-token`

describe('IDE URL validation', () => {
  it('accepts an absolute http(s) URL on a separate origin using the Studio page protocol', () => {
    expect(validateIdeEntryUrl(ENTRY_URL, ENVIRONMENT_ID, VIEW_ID)).toEqual({
      entryUrl: ENTRY_URL,
      ideOrigin: IDE_ORIGIN,
    })
  })

  it.each([
    ['relative URL', `${BOOTSTRAP_PATH}?token=entry-token`],
    ['network-path URL', `//ide.example.test${BOOTSTRAP_PATH}?token=entry-token`],
    ['same-origin URL', `${window.location.origin}${BOOTSTRAP_PATH}?token=entry-token`],
    ['protocol mismatch', `${studioProtocol === 'https:' ? 'http:' : 'https:'}//ide.example.test${BOOTSTRAP_PATH}?token=entry-token`],
    ['unsupported protocol', `ftp://ide.example.test${BOOTSTRAP_PATH}?token=t`],
    ['wrong environment', `${IDE_ORIGIN}/ide/a2000000-0000-4000-8000-000000000002/${VIEW_ID}/__ide/bootstrap?token=t`],
    ['wrong view', `${IDE_ORIGIN}/ide/${ENVIRONMENT_ID}/c2000000-0000-4000-8000-000000000002/__ide/bootstrap?token=t`],
    ['extra query parameter', `${ENTRY_URL}&other=value`],
    ['duplicate token', `${ENTRY_URL}&token=second`],
    ['missing token', `${IDE_ORIGIN}${BOOTSTRAP_PATH}`],
    ['userinfo', `${studioProtocol}//user:password@ide.example.test${BOOTSTRAP_PATH}?token=t`],
    ['fragment', `${ENTRY_URL}#fragment`],
    ['wrong path', `${IDE_ORIGIN}${BOOTSTRAP_PATH}/extra?token=t`],
  ])('rejects %s', (_description, entryUrl) => {
    expect(() => validateIdeEntryUrl(entryUrl, ENVIRONMENT_ID, VIEW_ID)).toThrow()
  })

  it('derives the session endpoint from the validated bootstrap entry', () => {
    const validated = validateIdeEntryUrl(ENTRY_URL, ENVIRONMENT_ID, VIEW_ID)
    expect(ideSessionUrl(validated)).toBe(`${IDE_ORIGIN}/ide/${ENVIRONMENT_ID}/${VIEW_ID}/__ide/session`)
  })
})
