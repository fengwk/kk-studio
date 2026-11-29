/**
 * 测试环境下的 Mock IndexedDB 实现。
 * 仅用于单元测试和自动化集成测试，不进入生产代码包。
 */

interface MockStoreData {
  keyPath: string
  data: Map<string, unknown>
  indexes: Map<string, { keyPath: string | string[] }>
}

interface MockDatabaseData {
  version: number
  stores: Map<string, MockStoreData>
  /** 数据库级事务串行链：保证后续事务等待前序 readwrite 事务完成后再执行（对齐 IndexedDB 事务调度规范）。 */
  txTail: Promise<void>
}

interface MockConnection {
  name: string
  db: Partial<IDBDatabase>
  closed: boolean
}

/** 附带连接观测与事件触发能力的 Mock IDBFactory。 */
export type MockIDBFactory = IDBFactory & {
  /** `open` 被调用的次数（含失败）。 */
  openCount(name: string): number
  /** 当前仍打开的连接数。 */
  liveConnectionCount(name: string): number
  /** 模拟其他标签页升级库版本：向该库全部打开的连接派发 `versionchange`。 */
  fireVersionChange(name: string): void
  /** 模拟浏览器意外关闭该库全部连接：标记关闭并派发 `close`。 */
  fireClose(name: string): void
}

export function createMockIDBFactory(options?: {
  shouldAbortTransaction?: boolean
  shouldFailRequest?: boolean
  shouldFailOpen?: boolean
  shouldBlockOpen?: boolean
  shouldAbortUpgrade?: boolean
  shouldFailGetAll?: boolean
  shouldFailDelete?: boolean
  shouldFailTransaction?: boolean
  shouldFailTransactionCreate?: boolean
}): MockIDBFactory {
  const databases = new Map<string, MockDatabaseData>()
  const openCalls = new Map<string, number>()
  const connections: MockConnection[] = []
  const liveConnections = (name: string) => connections.filter((c) => c.name === name && !c.closed)

  return {
    openCount: (name: string) => openCalls.get(name) ?? 0,
    liveConnectionCount: (name: string) => liveConnections(name).length,
    fireVersionChange: (name: string) => {
      for (const connection of liveConnections(name)) {
        connection.db.onversionchange?.call(connection.db as IDBDatabase, {} as IDBVersionChangeEvent)
      }
    },
    fireClose: (name: string) => {
      for (const connection of liveConnections(name)) {
        connection.closed = true
        connection.db.onclose?.call(connection.db as IDBDatabase, {} as Event)
      }
    },
    open: (name: string, version = 1) => {
      openCalls.set(name, (openCalls.get(name) ?? 0) + 1)
      const openReq: Record<string, unknown> = {
        result: null,
        error: null,
        onsuccess: null,
        onerror: null,
        onupgradeneeded: null,
        onblocked: null,
        transaction: null,
      }

      if (options?.shouldFailOpen) {
        setTimeout(() => {
          openReq.error = new Error('Mock open error')
          if (typeof openReq.onerror === 'function') {
            ;(openReq.onerror as (e: unknown) => void)({ target: openReq })
          }
        }, 0)
        return openReq as unknown as IDBOpenDBRequest
      }

      if (options?.shouldBlockOpen) {
        setTimeout(() => {
          if (typeof openReq.onblocked === 'function') {
            ;(openReq.onblocked as (e: unknown) => void)({ target: openReq })
          }
        }, 0)
        return openReq as unknown as IDBOpenDBRequest
      }

      setTimeout(() => {
        let dbRecord = databases.get(name)
        const existedBefore = dbRecord != null
        const oldVersion = dbRecord ? dbRecord.version : 0
        if (!dbRecord) {
          dbRecord = { version, stores: new Map(), txTail: Promise.resolve() }
          databases.set(name, dbRecord)
        }

        const createStoreObject = (
          txStore: MockStoreData | undefined,
          enqueueRequest?: (step: () => void) => void,
        ) => {
          const schedule = enqueueRequest ?? ((step: () => void) => {
            setTimeout(step, 0)
          })
          return {
            indexNames: {
              contains: (idxName: string) => txStore?.indexes.has(idxName) ?? false,
            } as unknown as DOMStringList,
            createIndex: (indexName: string, keyPath: string | string[]) => {
              txStore?.indexes.set(indexName, { keyPath })
              return {} as IDBIndex
            },
            put: (value: unknown) => {
              const req: Record<string, unknown> = { onsuccess: null, onerror: null, result: undefined }
              schedule(() => {
                if (options?.shouldFailRequest) {
                  req.error = new Error('Mock request error')
                  if (typeof req.onerror === 'function') {
                    ;(req.onerror as (e: unknown) => void)({ target: req })
                  }
                  return
                }
                const key = (value as Record<string, unknown>)[txStore?.keyPath ?? 'id'] as string
                txStore?.data.set(key, value)
                req.result = key
                if (typeof req.onsuccess === 'function') {
                  ;(req.onsuccess as (e: unknown) => void)({ target: req })
                }
              })
              return req as unknown as IDBRequest
            },
            get: (key: IDBValidKey) => {
              const req: Record<string, unknown> = { onsuccess: null, onerror: null, result: undefined }
              schedule(() => {
                req.result = txStore?.data.get(String(key))
                if (typeof req.onsuccess === 'function') {
                  ;(req.onsuccess as (e: unknown) => void)({ target: req })
                }
              })
              return req as unknown as IDBRequest
            },
            delete: (key: IDBValidKey) => {
              const req: Record<string, unknown> = { onsuccess: null, onerror: null, result: undefined }
              schedule(() => {
                if (options?.shouldFailDelete) {
                  req.error = new Error('Mock delete error')
                  if (typeof req.onerror === 'function') {
                    ;(req.onerror as (e: unknown) => void)({ target: req })
                  }
                  return
                }
                txStore?.data.delete(String(key))
                if (typeof req.onsuccess === 'function') {
                  ;(req.onsuccess as (e: unknown) => void)({ target: req })
                }
              })
              return req as unknown as IDBRequest
            },
            clear: () => {
              const req: Record<string, unknown> = { onsuccess: null, onerror: null }
              schedule(() => {
                txStore?.data.clear()
                if (typeof req.onsuccess === 'function') {
                  ;(req.onsuccess as (e: unknown) => void)({ target: req })
                }
              })
              return req as unknown as IDBRequest
            },
            index: (_indexName: string) => ({
              getAll: (query?: IDBValidKey | IDBKeyRange) => {
                const req: Record<string, unknown> = { onsuccess: null, onerror: null, result: [] }
                schedule(() => {
                  if (options?.shouldFailGetAll) {
                    req.error = new Error('Mock getAll error')
                    if (typeof req.onerror === 'function') {
                      ;(req.onerror as (e: unknown) => void)({ target: req })
                    }
                    return
                  }
                  const all = Array.from(txStore?.data.values() ?? [])
                  if (query !== undefined) {
                    const targetVal = String(query)
                    req.result = all.filter((item) => {
                      const record = item as Record<string, unknown>
                      return String(record.canvasId) === targetVal
                        || String(record.sessionKey) === targetVal
                    })
                  } else {
                    req.result = all
                  }
                  if (typeof req.onsuccess === 'function') {
                    ;(req.onsuccess as (e: unknown) => void)({ target: req })
                  }
                })
                return req as unknown as IDBRequest
              },
            }),
            getAll: () => {
              const req: Record<string, unknown> = { onsuccess: null, onerror: null, result: [] }
              schedule(() => {
                req.result = Array.from(txStore?.data.values() ?? [])
                if (typeof req.onsuccess === 'function') {
                  ;(req.onsuccess as (e: unknown) => void)({ target: req })
                }
              })
              return req as unknown as IDBRequest
            },
          }
        }

        const createTransactionObject = (storeNames: string | string[], mode?: IDBTransactionMode) => {
          const names = Array.isArray(storeNames) ? storeNames : [storeNames]
          const txStore = dbRecord?.stores.get(names[0] ?? '')
          let explicitlyAborted = false
          const requestQueue: Array<() => void> = []

          const tx: Record<string, unknown> = {
            oncomplete: null,
            onerror: null,
            onabort: null,
            error: null,
            mode: mode ?? 'readonly',
            objectStore: (_sName: string) =>
              createStoreObject(txStore, mode === 'versionchange' ? undefined : (step) => {
                requestQueue.push(step)
              }),
            abort: () => {
              explicitlyAborted = true
            },
            __isAborted: () => explicitlyAborted,
          }

          if (mode !== 'versionchange' && dbRecord) {
            const currentDb = dbRecord
            // 按事务创建顺序串行执行；单事务内请求按 FIFO 顺序依次执行，
            // 在回调中新排队的请求追加到队尾，同时满足事务隔离与单事务内请求顺序语义。
            currentDb.txTail = currentDb.txTail.then(
              () => new Promise<void>((finishTx) => {
                setTimeout(() => {
                  while (requestQueue.length > 0) {
                    const step = requestQueue.shift()
                    step?.()
                  }
                  if (options?.shouldFailTransaction) {
                    tx.error = new Error('Mock transaction error')
                    if (typeof tx.onerror === 'function') {
                      ;(tx.onerror as (e: unknown) => void)({ target: tx })
                    }
                  } else if (explicitlyAborted || options?.shouldAbortTransaction) {
                    tx.error = new Error('Mock transaction abort')
                    if (typeof tx.onabort === 'function') {
                      ;(tx.onabort as (e: unknown) => void)({ target: tx })
                    } else if (typeof tx.onerror === 'function') {
                      ;(tx.onerror as (e: unknown) => void)({ target: tx })
                    }
                  } else if (typeof tx.oncomplete === 'function') {
                    ;(tx.oncomplete as (e: unknown) => void)({ target: tx })
                  }
                  finishTx()
                }, 0)
              }),
            )
          }

          return tx as unknown as IDBTransaction
        }

        const connection: MockConnection = { name, db: {}, closed: false }
        const db: Partial<IDBDatabase> = {
          name,
          version,
          onversionchange: null,
          onclose: null,
          close: () => {
            connection.closed = true
          },
          objectStoreNames: {
            contains: (storeName: string) => dbRecord?.stores.has(storeName) ?? false,
          } as unknown as DOMStringList,
          createObjectStore: (storeName: string, storeOptions?: IDBObjectStoreParameters) => {
            const store: MockStoreData = {
              keyPath: (storeOptions?.keyPath as string) ?? 'id',
              data: new Map<string, unknown>(),
              indexes: new Map<string, { keyPath: string | string[] }>(),
            }
            dbRecord?.stores.set(storeName, store)
            return createStoreObject(store) as unknown as IDBObjectStore
          },
          transaction: (storeNames: string | string[], mode?: IDBTransactionMode) => {
            if (connection.closed) {
              throw new DOMException('The database connection is closing.', 'InvalidStateError')
            }
            if (options?.shouldFailTransactionCreate) {
              throw new Error('Mock transaction create error')
            }
            return createTransactionObject(storeNames, mode)
          },
        }

        connection.db = db
        connections.push(connection)
        openReq.result = db
        if (oldVersion < version && typeof openReq.onupgradeneeded === 'function') {
          const upgradeTx = createTransactionObject(['drafts'], 'versionchange') as unknown as Record<string, unknown>
          openReq.transaction = upgradeTx
          let upgradeThrew = false
          try {
            ;(openReq.onupgradeneeded as (e: unknown) => void)({
              target: openReq,
              oldVersion,
              newVersion: version,
            })
          } catch {
            upgradeThrew = true
          }
          const isAborted = upgradeThrew
            || options?.shouldAbortUpgrade === true
            || (typeof upgradeTx.__isAborted === 'function' && (upgradeTx.__isAborted as () => boolean)())
          if (isAborted) {
            connection.closed = true
            if (!existedBefore) {
              databases.delete(name)
            }
            const abortError = new DOMException('Mock upgrade transaction aborted', 'AbortError')
            upgradeTx.error = abortError
            if (typeof upgradeTx.onabort === 'function') {
              ;(upgradeTx.onabort as (e: unknown) => void)({ target: upgradeTx })
            }
            openReq.error = abortError
            if (typeof openReq.onerror === 'function') {
              ;(openReq.onerror as (e: unknown) => void)({ target: openReq })
            }
            return
          }
        }
        if (typeof openReq.onsuccess === 'function') {
          ;(openReq.onsuccess as (e: unknown) => void)({ target: openReq })
        }
      }, 0)

      return openReq as unknown as IDBOpenDBRequest
    },
    deleteDatabase: (_name: string) => {
      const req: Record<string, unknown> = { onsuccess: null, onerror: null }
      setTimeout(() => {
        if (typeof req.onsuccess === 'function') {
          ;(req.onsuccess as (e: unknown) => void)({ target: req })
        }
      }, 0)
      return req as unknown as IDBOpenDBRequest
    },
    cmp: () => 0,
    databases: () => Promise.resolve([]),
  } as unknown as MockIDBFactory
}
