import { openSharedDatabase } from '@/shared/lib/indexed-db'
import { scopedStorageKey } from '@/shared/deployment-scope'

export const DRAFT_STORE = 'threadDrafts'
export const PENDING_STORE = 'pendingMessages'

/** 每个账号一库。草稿和未决请求各自按分支唯一，升级时保留已存在的草稿。 */
export function openThreadDatabase(factory: IDBFactory, userId: string): Promise<IDBDatabase> {
  if (!userId.trim()) throw new Error('userId is required to access thread storage')
  return openSharedDatabase(factory, scopedStorageKey(`thread-drafts:${userId}`), 2, db => {
    for (const name of [DRAFT_STORE, PENDING_STORE]) {
      if (!db.objectStoreNames.contains(name)) db.createObjectStore(name, { keyPath: 'threadId' })
    }
  })
}
