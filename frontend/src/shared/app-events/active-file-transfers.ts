import type { OpenedRelay } from '@/platform/mux'

export interface ActiveFileTransfer {
  readonly spaceId: string
  readonly environmentId: string
  readonly route: OpenedRelay['route']
}

/** Tab-local display state, one entry per authenticated carrier. No tickets or file metadata. */
export class ActiveFileTransfers {
  private entries: readonly ActiveFileTransfer[] = []
  private readonly listeners = new Set<() => void>()

  readonly snapshot = () => this.entries
  readonly subscribe = (notify: () => void) => {
    this.listeners.add(notify)
    return () => { this.listeners.delete(notify) }
  }

  track(spaceId: string, environmentId: string, { route, session }: OpenedRelay) {
    const entry = { spaceId, environmentId, route }
    this.publish([...this.entries, entry])
    void session.closed.then(() => this.publish(this.entries.filter(item => item !== entry)))
  }

  private publish(entries: readonly ActiveFileTransfer[]) {
    this.entries = entries
    for (const notify of this.listeners) notify()
  }
}
