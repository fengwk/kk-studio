import { beforeEach, describe, expect, it, vi } from 'vitest'

import { act, renderHook } from '@testing-library/react'
import { useThreadDraftRecord } from '../thread-draft/useThreadDraftRecord'
import { translate } from '@/shared/i18n'
import { draftText } from '@/test-support/composer-fixtures'
import { createMockIDBFactory, type MockIDBFactory } from '@/test-support/mock-idb'
import {
  createAttachmentPart,
  createResourcePart,
  createTextPart,
} from '@/features/thread/composer/composer-parts'
import {
  applyStopReceipt,
  loadThreadDraft,
  restoreThreadDraftParts,
  saveThreadDraftParts,
  type ThreadDraftRecord,
} from '@/features/thread/runtime/state/thread-draft-store'
import type {
  HarnessCancelledInputDTO,
  HarnessStoppedThreadReceiptDTO,
} from '@/shared/api/generated/contracts'

/**
 * 绑定 Thread 草稿记录（thread-draft-store）的行为契约。
 *
 * 这里覆盖的是「刷新恢复 / 多标签并发 / Stop 回执重放」下用户可见的事实：草稿持久化边界、
 * 失败回填的判定、以及 (threadId, stopRequestId) 的原子幂等合并。
 * 全部用例使用 test-setup 注入的 Mock IndexedDB（每个用例都是全新 factory，因此连接与写链都是空的）。
 */

const FILE_TOKEN = '00000000-0000-0000-0000-000000000001'
const TEMP_RECEIPT_ID = '2004449425989131639'
const USER_A = 'u-alice'
const USER_B = 'u-bob'

let threadSeq = 0
let threadId = ''

beforeEach(() => {
  threadId = nextThreadId('main')
})

function nextThreadId(label: string): string {
  threadSeq += 1
  return `thread-draft-${label}-${threadSeq}`
}

/** canonical ThreadCommandPayload JSON：{message:<USER AgentMessage>}。 */
function cancelledUserMessage(sequence: number, text: string): HarnessCancelledInputDTO {
  return {
    sequence: String(sequence),
    idempotencyKey: `idempotency-${sequence}`,
    type: 'USER_MESSAGE',
    payload: {
      message: { role: 'USER', contents: [{ type: 'text', text }] },
    },
  }
}

/** durable USER 内容的 resource 形态：回填后必须仍可再次发送。 */
function cancelledUserResource(sequence: number, name: string): HarnessCancelledInputDTO {
  return {
    sequence: String(sequence),
    idempotencyKey: `idempotency-${sequence}`,
    type: 'USER_MESSAGE',
    payload: {
      message: {
        role: 'USER',
        contents: [{ type: 'resource', fileToken: FILE_TOKEN, name, preview: 'preview' }],
      },
    },
  }
}

/** 临时附件取消后按执行环境相对路径回填为文本。 */
function cancelledUserTempFile(sequence: number, name: string, relativePath: string): HarnessCancelledInputDTO {
  return {
    sequence: String(sequence),
    idempotencyKey: `idempotency-${sequence}`,
    type: 'USER_MESSAGE',
    payload: {
      message: {
        role: 'USER',
        contents: [{ type: 'temp_file', receiptId: TEMP_RECEIPT_ID, name, relativePath }],
      },
    },
  }
}

function stopReceipt(
  forThreadId: string,
  stopRequestId: string,
  cancelledInputs: HarnessCancelledInputDTO[],
): HarnessStoppedThreadReceiptDTO {
  return {
    threadId: forThreadId,
    stopRequestId,
    stopBoundaryEntryId: 'turn-end-entry',
    cancelledCommandCount: cancelledInputs.length,
    cancelledInputs,
  }
}

async function readRecord(forThreadId: string, userId = USER_A): Promise<ThreadDraftRecord> {
  const record = await loadThreadDraft(userId, forThreadId)
  expect(record).not.toBeNull()
  if (record == null) {
    throw new Error(`thread draft record is missing: ${forThreadId}`)
  }
  return record
}

/** 第二个 store 实例：与首个实例各自持有写链，用来真实模拟同库的两个标签页。 */
async function importTwoTabStore() {
  vi.resetModules()
  await import('@/test-support/deployment-fixture')
  return import('@/features/thread/runtime/state/thread-draft-store')
}

function occurrences(haystack: string, needle: string): number {
  return haystack.split(needle).length - 1
}

describe('thread draft store', () => {
  it('isolates the same account and large thread number on different deployments', async () => {
    const id = '9007199254740993'
    await saveThreadDraftParts('1', id, [createTextPart('first deployment')], [])
    vi.resetModules()
    const scope = await import('@/shared/deployment-scope')
    expect(() => scope.getDeploymentId()).toThrow('Deployment not initialized')
    expect(() => scope.bindDeployment('invalid')).toThrow('Invalid deployment ID')
    expect(scope.bindDeployment('abc00000-0000-4000-8000-000000000002')).toBe(true)
    const other = await import('./thread-draft-store')
    expect(await other.loadThreadDraft('1', id)).toBeNull()
    await other.saveThreadDraftParts('1', id, [createTextPart('second deployment')], [])
    expect(scope.bindDeployment('abc00000-0000-4000-8000-000000000001')).toBe(false)
    expect(draftText((await loadThreadDraft('1', id))!.parts)).toBe('first deployment')
    expect(draftText((await other.loadThreadDraft('1', id))!.parts)).toBe('second deployment')
  })

  it('persists parts across a save/load round-trip, drops attachment parts, and isolates across users', async () => {
    // 测试意图：草稿记录是刷新恢复的唯一事实源；attachment part 依赖页面内上传注册表，落盘时被过滤；不同用户互不可见。
    expect(await loadThreadDraft(USER_A, threadId)).toBeNull()

    const text = createTextPart('hello')
    const resource = createResourcePart(FILE_TOKEN, 'report.pdf', 'preview')
    const attachment = createAttachmentPart('upload-1', 'local.png')
    await saveThreadDraftParts(USER_A, threadId, [text, attachment, resource], [])

    const record = await readRecord(threadId)
    expect(record.parts).toEqual([text, resource])
    expect(record.parts.some((part) => part.type === 'attachment')).toBe(false)
    expect(record.appliedStopRequestIds).toEqual([])
    expect(await loadThreadDraft(USER_B, threadId)).toBeNull()
  })

  it('restores failed message parts only into an empty draft, idempotently', async () => {
    // 测试意图：失败消息回填只允许写进「没有可发送内容」的草稿；已有非空草稿绝不覆盖，重复回填只保留一份。
    const failedParts = [createTextPart('failed message')]
    const untouchedThreadId = nextThreadId('untouched')

    // 提交清空后的空记录只接受原请求回填。
    await saveThreadDraftParts(USER_A, untouchedThreadId, [], [], 'submit')
    expect(await restoreThreadDraftParts(USER_A, untouchedThreadId, failedParts, 'other')).toBe(false)
    expect(await restoreThreadDraftParts(USER_A, untouchedThreadId, failedParts, 'submit')).toBe(true)
    expect(draftText((await readRecord(untouchedThreadId)).parts)).toBe('failed message')

    // 只有空白文本的草稿同样没有可发送内容。
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('   ')], [], 'submit')
    expect(await restoreThreadDraftParts(USER_A, threadId, failedParts, 'submit')).toBe(true)
    expect(draftText((await readRecord(threadId)).parts)).toBe('failed message')

    // 已存在不同的非空草稿：保留现有草稿，不覆盖。
    expect(await restoreThreadDraftParts(USER_A, threadId, [createTextPart('draft kept')], 'submit')).toBe(false)
    expect(draftText((await readRecord(threadId)).parts)).toBe('failed message')

    // 同一草稿重复回填：幂等为 true，记录里只有一份。
    expect(await restoreThreadDraftParts(USER_A, threadId, failedParts, 'submit')).toBe(true)
    const record = await readRecord(threadId)
    expect(record.parts).toHaveLength(1)
    expect(draftText(record.parts)).toBe('failed message')
  })

  it('merges a stop receipt into the existing draft', async () => {
    // 测试意图：回执一旦应用，取消的 USER_MESSAGE 前置于草稿，并记录回执身份。
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('draft')], [])
    const merged = await applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-1', [
        cancelledUserMessage(1, 'cancelled message'),
      ]),
    )

    expect(merged.parts).toEqual([
      expect.objectContaining({ type: 'text', text: 'cancelled message\n\ndraft' }),
    ])

    const record = await readRecord(threadId)
    expect(draftText(record.parts)).toBe('cancelled message\n\ndraft')
    expect(record.appliedStopRequestIds).toEqual(['stop-1'])
  })

  it('restores durable resource content from a cancelled message as a resource part', async () => {
    // 测试意图：取消消息携带的 durable resource 回填后仍是可再次发送的 resource part，不降级成文本。
    const merged = await applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-resource', [cancelledUserResource(1, 'report.pdf')]),
    )

    expect(merged.parts).toEqual([
      expect.objectContaining({
        type: 'resource',
        fileToken: FILE_TOKEN,
        name: 'report.pdf',
        preview: 'preview',
      }),
    ])
  })

  it('restores temp_file content from a cancelled message as an attachment path line', async () => {
    const merged = await applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-temp', [
        cancelledUserTempFile(1, 'photo.png', '.kk-studio/temp/e/7/photo.png'),
      ]),
    )

    expect(merged.parts).toEqual([
      expect.objectContaining({
        type: 'text',
        text: 'Attachment path: .kk-studio/temp/e/7/photo.png',
      }),
    ])
  })

  it('applies the same stop receipt only once and never duplicates the restored text', async () => {
    // 测试意图：(threadId, stopRequestId) 是回执身份；Stop 响应与 snapshot 双通道投递同一回执时不得重复回填。
    const receipt = stopReceipt(threadId, 'stop-1', [cancelledUserMessage(1, 'cancelled message')])

    const first = await applyStopReceipt(USER_A, receipt)
    expect(draftText(first.parts)).toBe('cancelled message')

    // 重复回执返回同一份记录，供尚未读到它的标签页同步，且不重复追加。
    const second = await applyStopReceipt(USER_A, receipt)
    expect(second.appliedStopRequestIds).toEqual(['stop-1'])
    expect(draftText(second.parts)).toBe('cancelled message')
    expect(occurrences(draftText(second.parts), 'cancelled message')).toBe(1)

    const record = await readRecord(threadId)
    expect(record.appliedStopRequestIds).toEqual(['stop-1'])
    expect(draftText(record.parts)).toBe('cancelled message')
    expect(occurrences(draftText(record.parts), 'cancelled message')).toBe(1)
  })

  it('merges a child thread receipt into the child record only', async () => {
    // 测试意图：子 Thread 的 Stop 回执写它自己的记录，绝不进入父 Thread 的输入框。
    const parentThreadId = nextThreadId('parent')
    const childThreadId = nextThreadId('child')
    await saveThreadDraftParts(USER_A, parentThreadId, [createTextPart('parent draft')], [])

    const childRecord = await applyStopReceipt(
      USER_A,
      stopReceipt(childThreadId, 'stop-child', [cancelledUserMessage(1, 'child cancelled')]),
    )
    expect(draftText(childRecord.parts)).toBe('child cancelled')

    const parent = await readRecord(parentThreadId)
    expect(draftText(parent.parts)).toBe('parent draft')
    expect(parent.appliedStopRequestIds).toEqual([])

    const child = await readRecord(childThreadId)
    expect(draftText(child.parts)).toBe('child cancelled')
    expect(child.appliedStopRequestIds).toEqual(['stop-child'])
  })

  it('ignores any caller-supplied draft snapshot and merges on the persisted record', async () => {
    // 测试意图：跨标签页场景下调用方的 draft 快照可能已经过期；合并只能以持久记录为事实源，
    // 绝不用过期整份快照覆盖另一个标签页已经落盘的新输入。
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('newer draft from another tab')], [])

    const merged = await applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-record-only', [cancelledUserMessage(1, 'cancelled')]),
    )

    expect(draftText(merged.parts)).toBe('cancelled\n\nnewer draft from another tab')
    expect(draftText((await readRecord(threadId)).parts)).toBe('cancelled\n\nnewer draft from another tab')
  })

  it('filters malformed resource metadata without changing valid draft parts', async () => {
    const valid = createResourcePart(FILE_TOKEN, 'image', 'preview')
    await saveThreadDraftParts(USER_A, threadId, [
      valid,
      { ...valid, partId: 'bad-preview', preview: 1 } as unknown as typeof valid,
      { ...valid, partId: 'bad-tier', imageTier: 'bad' } as unknown as typeof valid,
      createAttachmentPart('local', 'file'),
    ], [])
    expect((await readRecord(threadId)).parts).toEqual([valid])
  })

  it('protects unseen receipts across two editing tabs until delayed replay', async () => {
    function openTab() {
      const input = {
        userId: USER_A, threadId, initialParts: [], stopReceipts: [],
        boundThreadIdRef: { current: threadId }, bindingEpochRef: { current: 1 },
        isStillBound: () => true, setActionError: vi.fn(),
      }
      return renderHook(() => useThreadDraftRecord(input)).result
    }
    const a = openTab()
    const b = openTab()
    const first = stopReceipt(threadId, 'one', [cancelledUserMessage(1, 'first')])
    const second = stopReceipt(threadId, 'two', [cancelledUserMessage(2, 'second')])
    await act(async () => {
      a.current.setDraft([createTextPart('A')])
      await a.current.applyStopReceipts([first], threadId, 1)
      b.current.setDraft([createTextPart('B')])
      await b.current.applyStopReceipts([second], threadId, 1)
      await readRecord(threadId)
    })
    expect(draftText(a.current.draft)).toBe('first\n\nA')
    expect(draftText(b.current.draft)).toBe('second\n\nB')
    const conflict = translate('ai.runtime.action.draftWriteConflict')
    expect(b.current.draftRestoreError).toBe(conflict)
    const protectedRecord = await readRecord(threadId)
    expect(draftText(protectedRecord.parts)).toBe('second\n\nfirst\n\nA')
    expect(protectedRecord.appliedStopRequestIds).toEqual(['one', 'two'])

    await act(async () => {
      await b.current.applyStopReceipts([second], threadId, 1)
    })
    expect(b.current.draftRestoreError).toBe(conflict)
    expect(draftText(b.current.draft)).toBe('second\n\nB')
    expect(await readRecord(threadId)).toEqual(protectedRecord)

    const child = stopReceipt(nextThreadId('child'), 'two', [])
    await act(async () => {
      await b.current.applyStopReceipts([child, child], threadId, 1)
    })
    expect(b.current.draftRestoreError).toBe(conflict)

    await act(async () => {
      await b.current.applyStopReceipts([first, second, first], threadId, 1)
      await readRecord(threadId)
    })
    expect(draftText(b.current.draft)).toBe('first\n\nsecond\n\nB')
    expect(b.current.draftRestoreError).toBeNull()
    const saved = await readRecord(threadId)
    expect(saved.appliedStopRequestIds).toEqual(['one', 'two'])
    expect(draftText(saved.parts)).toBe('first\n\nsecond\n\nB')
  })

  it('deduplicates concurrent delivery of one receipt and permits a subsequent full save', async () => {
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('tab A edit')], [])

    const [tabA, tabB] = await Promise.all([
      applyStopReceipt(USER_A, stopReceipt(threadId, 'stop-shared', [cancelledUserMessage(1, 'cancelled once')])),
      applyStopReceipt(USER_A, stopReceipt(threadId, 'stop-shared', [cancelledUserMessage(1, 'cancelled once')])),
    ])
    expect(draftText(tabA.parts)).toBe('cancelled once\n\ntab A edit')
    expect(tabB).toEqual(tabA)
    expect(occurrences(draftText(tabA.parts), 'cancelled once')).toBe(1)
    expect(occurrences(draftText(tabB.parts), 'cancelled once')).toBe(1)

    // 标签页 B 在同步到回执内容后继续编辑（同链保存，携带已观察 generation），不得丢掉回填内容。
    const saved = await saveThreadDraftParts(
      USER_A,
      threadId,
      [createTextPart('tab B edit'), createTextPart('\n\ncancelled once')],
      tabB.appliedStopRequestIds,
    )
    expect(saved).toEqual({ status: 'SAVED' })

    const record = await readRecord(threadId)
    const text = draftText(record.parts)
    expect(occurrences(text, 'cancelled once')).toBe(1)
    expect(text).toContain('tab B edit')
    expect(record.appliedStopRequestIds).toEqual(['stop-shared'])
  })

  it('keeps same-tab serialized edits correct around a receipt merge', async () => {
    // 测试意图：同一条写链上的编辑严格按调用顺序提交。合并前入队的编辑先于合并提交（不会被误判为
    // 陈旧），合并基于它落盘后的记录；合并后的编辑携带新观察到的 generation，双方内容都保留。
    const inFlight = saveThreadDraftParts(USER_A, threadId, [createTextPart('in-flight edit')], [])
    const merge = applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-in-flight', [cancelledUserMessage(1, 'cancelled')]),
    )

    expect(await inFlight).toEqual({ status: 'SAVED' })
    const merged = await merge
    expect(draftText(merged.parts)).toBe('cancelled\n\nin-flight edit')

    expect(await saveThreadDraftParts(
      USER_A,
      threadId,
      [createTextPart('cancelled\n\nin-flight edit\n\nafter')],
      merged.appliedStopRequestIds,
    )).toEqual({ status: 'SAVED' })

    const record = await readRecord(threadId)
    expect(draftText(record.parts)).toBe('cancelled\n\nin-flight edit\n\nafter')
    expect(record.appliedStopRequestIds).toEqual(['stop-in-flight'])
  })

  it('rejects a stale save committing after another tab merged a receipt, keeping restored text and ids together', async () => {
    // 测试意图：另一个标签页已合并回执后，本标签页在合并之前捕获的整份旧草稿仍会提交。
    // 若放行这次覆盖写，记录里会只剩回执 id 而恢复文本永久丢失（此后也不会再回填）。
    // 两个标签页共享同一 IndexedDB，但写链各自独立：用两个模块实例真实模拟。
    const otherTab = await importTwoTabStore()
    expect(await otherTab.saveThreadDraftParts(USER_A, threadId, [createTextPart('old draft')], []))
      .toEqual({ status: 'SAVED' })

    const merged = await applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-cross-tab', [cancelledUserMessage(1, 'cancelled')]),
    )
    expect(draftText(merged.parts)).toBe('cancelled\n\nold draft')

    // 陈旧整份写入（内容来自合并之前，且尚未观察该回执）随后提交。
    const outcome = await otherTab.saveThreadDraftParts(USER_A, threadId, [createTextPart('old draft + stale edit')], [])
    expect(outcome.status).toBe('STALE')
    if (outcome.status !== 'STALE') {
      throw new Error('expected a stale save outcome')
    }
    expect(outcome.record.appliedStopRequestIds).toEqual(['stop-cross-tab'])
    expect(draftText(outcome.record.parts)).toBe('cancelled\n\nold draft')

    // 持久记录不可分离：回执 id 存在就一定有对应恢复文本；刷新（重新读取）仍可读到。
    const record = await readRecord(threadId)
    expect(record.appliedStopRequestIds).toEqual(['stop-cross-tab'])
    expect(draftText(record.parts)).toBe('cancelled\n\nold draft')
  })

  it('serializes concurrent receipt merges for the same thread', async () => {
    // 测试意图：两个标签页同时合并不同回执时读改写必须串行，否则后写者会丢掉先写者的回填。
    await Promise.all([
      applyStopReceipt(USER_A, stopReceipt(threadId, 'stop-a', [cancelledUserMessage(1, 'message A')])),
      applyStopReceipt(USER_A, stopReceipt(threadId, 'stop-b', [cancelledUserMessage(2, 'message B')])),
    ])

    const record = await readRecord(threadId)
    expect(record.appliedStopRequestIds).toEqual(['stop-a', 'stop-b'])
    const text = draftText(record.parts)
    expect(occurrences(text, 'message A')).toBe(1)
    expect(occurrences(text, 'message B')).toBe(1)
  })

  it('shares one connection per user database and reopens it after versionchange or close', async () => {
    // 测试意图：同一用户的读写复用一条连接；其他标签页升级或浏览器意外关闭连接后释放并自动重开；
    // 用户库彼此独立，一个用户的连接被释放不影响另一个用户。
    const factory = window.indexedDB as MockIDBFactory
    const aliceDb = 'kk-studio:abc00000-0000-4000-8000-000000000001:thread-drafts:u-alice'
    const bobDb = 'kk-studio:abc00000-0000-4000-8000-000000000001:thread-drafts:u-bob'

    await saveThreadDraftParts(USER_A, threadId, [createTextPart('one')], [])
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('two')], [])
    await loadThreadDraft(USER_A, threadId)
    await saveThreadDraftParts(USER_B, threadId, [createTextPart('bob')], [])
    expect(factory.openCount(aliceDb)).toBe(1)
    expect(factory.openCount(bobDb)).toBe(1)

    factory.fireVersionChange(aliceDb)
    expect(factory.liveConnectionCount(aliceDb)).toBe(0)

    await saveThreadDraftParts(USER_A, threadId, [createTextPart('after upgrade')], [])
    expect(draftText((await readRecord(threadId)).parts)).toBe('after upgrade')
    expect(factory.openCount(aliceDb)).toBe(2)
    expect(draftText((await readRecord(threadId, USER_B)).parts)).toBe('bob')
    expect(factory.openCount(bobDb)).toBe(1)

    factory.fireClose(aliceDb)
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('after close')], [])
    expect(draftText((await readRecord(threadId)).parts)).toBe('after close')
    expect(factory.openCount(aliceDb)).toBe(3)
    expect(factory.openCount(bobDb)).toBe(1)
  })

  it('rejects when IndexedDB cannot be opened, does not cache failure, and retries on next access', async () => {
    // 测试意图：存储资源不可用必须显式失败，绝不能以 null 静默冒充「没有草稿」；且打开失败不缓存，恢复后可重试成功。
    const failing = createMockIDBFactory({ shouldFailOpen: true })
    const healthy = createMockIDBFactory()
    const open = vi.fn<IDBFactory['open']>()
      .mockImplementationOnce((name, version) => failing.open(name, version))
      .mockImplementationOnce((name, version) => failing.open(name, version))
      .mockImplementation((name, version) => healthy.open(name, version))
    Object.defineProperty(window, 'indexedDB', {
      configurable: true,
      writable: true,
      value: { open } as unknown as IDBFactory,
    })

    await expect(loadThreadDraft(USER_A, threadId)).rejects.toThrow()
    await expect(saveThreadDraftParts(USER_A, threadId, [createTextPart('draft')], [])).rejects.toThrow()

    await expect(saveThreadDraftParts(USER_A, threadId, [createTextPart('recovered')], []))
      .resolves.toEqual({ status: 'SAVED' })
    expect(draftText((await readRecord(threadId)).parts)).toBe('recovered')
    expect(open).toHaveBeenCalledTimes(3)
  })

  it('rejects when the IndexedDB transaction fails so callers can surface it', async () => {
    // 测试意图：事务失败不得被吞掉成「保存成功」；调用方需要据此向用户暴露草稿未落盘。
    Object.defineProperty(window, 'indexedDB', {
      configurable: true,
      writable: true,
      value: createMockIDBFactory({ shouldFailTransaction: true }),
    })

    await expect(saveThreadDraftParts(USER_A, threadId, [createTextPart('draft')], [])).rejects.toThrow()
  })

  it('applies a receipt to the record cleared by the queued send-time draft clear', async () => {
    // 测试意图：发送时的草稿清空是排队写入；紧随其后的回执合并必须基于清空后的记录，
    // 否则已发送的消息会被当作未消费草稿重新回填到输入框。
    await saveThreadDraftParts(USER_A, threadId, [createTextPart('sent draft')], [])

    const cleared = saveThreadDraftParts(USER_A, threadId, [], [])
    const merged = applyStopReceipt(
      USER_A,
      stopReceipt(threadId, 'stop-after-send', [cancelledUserMessage(1, 'cancelled after send')]),
    )

    await merged
    await cleared

    const text = draftText((await readRecord(threadId)).parts)
    expect(text).toBe('cancelled after send')
    expect(occurrences(text, 'sent draft')).toBe(0)
  })
})
