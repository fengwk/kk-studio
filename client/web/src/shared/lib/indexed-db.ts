/**
 * IndexedDB 共享连接。
 *
 * 每个 `(IDBFactory, 库名)` 只保持一条惰性打开、可复用的连接，所有读写事务都复用它：
 *
 * - 其他标签页升级库版本或删除库时收到 `versionchange`，立即清缓存并关闭连接，不阻塞对方；
 * - 连接被浏览器意外关闭（`close` 事件）时移出缓存；
 * - 打开失败、升级异常/中止或 `blocked` 时不缓存失败结果，下一次调用重新打开。
 *
 * 移出缓存后，下一次调用按当前代码的版本重新打开。
 */

export type IndexedDbUpgrade = (db: IDBDatabase) => void

const connections = new WeakMap<IDBFactory, Map<string, Promise<IDBDatabase>>>()

/** 返回库的共享连接；首次调用或连接失效后才真正打开，`upgrade` 在 versionchange 事务内创建结构。 */
export function openSharedDatabase(
  factory: IDBFactory,
  name: string,
  version: number,
  upgrade: IndexedDbUpgrade,
): Promise<IDBDatabase> {
  let byName = connections.get(factory)
  if (byName == null) {
    byName = new Map()
    connections.set(factory, byName)
  }
  const cached = byName.get(name)
  if (cached != null) {
    return cached
  }

  const cache = byName
  let settled = false
  let cachedInMap = false

  function evict(): void {
    if (cachedInMap && cache.get(name) === connection) {
      cache.delete(name)
    }
  }

  const connection = new Promise<IDBDatabase>((resolve, reject) => {
    function fail(error: unknown): void {
      if (settled) {
        return
      }
      settled = true
      evict()
      reject(error)
    }

    let request: IDBOpenDBRequest
    try {
      request = factory.open(name, version)
    } catch (error) {
      fail(error)
      return
    }

    request.onupgradeneeded = () => {
      const tx = request.transaction
      if (settled) {
        abortQuietly(tx)
        return
      }
      if (tx != null) {
        tx.onabort = () => {
          fail(tx.error ?? request.error ?? new Error(`IndexedDB ${name} upgrade aborted`))
        }
      }
      try {
        upgrade(request.result)
      } catch (error) {
        abortQuietly(tx)
        fail(error)
      }
    }

    request.onblocked = () => {
      fail(new Error(`IndexedDB ${name} open blocked by another connection`))
    }

    request.onsuccess = () => {
      const db = request.result
      if (settled) {
        db.close()
        return
      }
      settled = true
      db.onversionchange = () => {
        evict()
        db.close()
      }
      db.onclose = evict
      resolve(db)
    }

    request.onerror = () => {
      fail(request.error ?? new Error(`Failed to open IndexedDB ${name}`))
    }
  })

  if (!settled) {
    cachedInMap = true
    cache.set(name, connection)
  }
  return connection
}

function abortQuietly(tx: IDBTransaction | null): void {
  if (tx == null) {
    return
  }
  try {
    tx.abort()
  } catch {
    // 事务可能已结束或中止，忽略二次中止异常。
  }
}
