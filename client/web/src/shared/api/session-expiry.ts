// Object identity also distinguishes generations: relogin replaces it even for the same account.
export let pageIdentity: { accountId: string | null } | undefined

export function bindPageAccount(accountId: string | null) {
  pageIdentity = { accountId }
}

export function releasePageAccount() {
  pageIdentity = undefined
}

export const sessionExpiry = new EventTarget()

export function notifySessionExpired() {
  sessionExpiry.dispatchEvent(new Event('expired'))
}
