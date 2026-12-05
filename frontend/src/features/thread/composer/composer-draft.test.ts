import { describe, expect, it } from 'vitest'
import {
  clearSentComposerDraft,
  loadUnknownUploads,
  persistPendingUnknownUpload,
  removeStoredUnknownUpload,
  restoreComposerDraft,
  storeComposerDraft,
  storeUnknownUploads,
} from '@/features/thread/composer/composer-draft'
import {
  createAttachmentPart,
  createResourcePart,
  createTextPart,
  partsToMessageContents,
  partsToText,
} from '@/features/thread/composer/composer-parts'

/** 与生产实现同构的持久化键：草稿正文存在 `kk-studio.composer-draft:<scope>`。 */
const draftKey = (scope: string): string => `kk-studio.composer-draft:${scope}`

class MemoryStorage implements Storage {
  private readonly values = new Map<string, string>()

  get length(): number {
    return this.values.size
  }

  clear(): void {
    this.values.clear()
  }

  getItem(key: string): string | null {
    return this.values.get(key) ?? null
  }

  key(index: number): string | null {
    return Array.from(this.values.keys())[index] ?? null
  }

  removeItem(key: string): void {
    this.values.delete(key)
  }

  setItem(key: string, value: string): void {
    this.values.set(key, value)
  }
}

describe('composer draft storage', () => {
  it('round-trips the exact non-empty text draft', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'

    // 前后空白和换行属于用户草稿，持久化后必须逐字恢复。
    storeComposerDraft(scope, [createTextPart('  first\nsecond  ')], storage)

    expect(JSON.parse(storage.getItem(draftKey(scope)) ?? '')).toEqual({
      parts: [{ type: 'text', text: '  first\nsecond  ' }],
    })
    expect(partsToText(restoreComposerDraft(scope, [], storage))).toBe('  first\nsecond  ')
  })

  it('round-trips ordered text and durable resources with fresh part ids', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    const source = [
      createTextPart('before'),
      createResourcePart('00000000-0000-0000-0000-000000000001', 'a.txt'),
      createTextPart('after'),
    ]

    storeComposerDraft(scope, source, storage)
    const restored = restoreComposerDraft(scope, [], storage)

    expect(partsToMessageContents(restored)).toEqual([
      { type: 'TEXT', text: 'before' },
      {
        type: 'RESOURCE',
        blobId: '00000000-0000-0000-0000-000000000001',
        name: 'a.txt',
      },
      { type: 'TEXT', text: 'after' },
    ])
    expect(restored.map((part) => part.partId)).not.toEqual(
      source.map((part) => part.partId),
    )
  })

  it('round-trips resource parts with explicit imageTier', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t-tier'
    const source = [
      createResourcePart('00000000-0000-0000-0000-000000000001', 'photo.png', undefined, '1080P'),
      createResourcePart('00000000-0000-0000-0000-000000000002', 'orig.png', undefined, 'ORIGINAL'),
    ]

    storeComposerDraft(scope, source, storage)
    const restored = restoreComposerDraft(scope, [], storage)

    expect(partsToMessageContents(restored)).toEqual([
      {
        type: 'RESOURCE',
        blobId: '00000000-0000-0000-0000-000000000001',
        name: 'photo.png',
        imageTier: '1080P',
      },
      {
        type: 'RESOURCE',
        blobId: '00000000-0000-0000-0000-000000000002',
        name: 'orig.png',
        imageTier: 'ORIGINAL',
      },
    ])
  })

  it('preserves text and durable resource identity when a draft also has an attachment', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    const blobId = '00000000-0000-0000-0000-000000000001'

    // 重新打开草稿时，可持久化内容仍在；临时上传和签名预览不会写入 scope。
    storeComposerDraft(scope, [
      createTextPart(' before '),
      createAttachmentPart('upload-1', 'temp.txt'),
      createResourcePart(blobId, 'photo.png', 'https://storage.example.test/preview?X-Amz-Signature=example', '720P'),
      createTextPart('\nafter'),
    ], storage)

    expect(JSON.parse(storage.getItem(draftKey(scope))!)).toEqual({
      parts: [
        { type: 'text', text: ' before ' },
        { type: 'resource', blobId, name: 'photo.png', imageTier: '720P' },
        { type: 'text', text: '\nafter' },
      ],
    })
    expect(partsToMessageContents(restoreComposerDraft(scope, [], storage))).toEqual([
      { type: 'TEXT', text: ' before ' },
      { type: 'RESOURCE', blobId, name: 'photo.png', imageTier: '720P' },
      { type: 'TEXT', text: '\nafter' },
    ])
  })

  it.each([
    ['attachment-only', [createAttachmentPart('upload-1', 'a.txt')]],
    ['blank', [createTextPart(' \n ')]],
  ])('clears stale storage for a %s draft', (_kind, parts) => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    storeComposerDraft(scope, [createTextPart('stale')], storage)

    storeComposerDraft(scope, parts, storage)

    expect(storage.getItem(draftKey(scope))).toBeNull()
    expect(restoreComposerDraft(scope, [], storage)).toEqual([])
  })

  it('removes a previously stored preview without losing draft text or resource identity', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    const resource = {
      type: 'resource', blobId: '00000000-0000-0000-0000-000000000001', name: 'photo.png', imageTier: '1080P',
    }
    const text = { type: 'text', text: 'draft' }
    storage.setItem(draftKey(scope), JSON.stringify({
      parts: [text, { ...resource, preview: 'https://storage.example.test/preview?X-Amz-Signature=example' }],
    }))

    const restored = restoreComposerDraft(scope, [], storage)

    expect(restored[1]).not.toHaveProperty('preview')
    expect(JSON.parse(storage.getItem(draftKey(scope))!)).toEqual({ parts: [text, resource] })
  })

  it('clears the durable subset after send confirmation but leaves newer edits intact', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    const parts = [createTextPart(' sent '), createAttachmentPart('upload-1', 'file.txt'), createTextPart('text ')]
    const message = partsToMessageContents(parts)
    storeComposerDraft(scope, [...parts, createTextPart('new edit')], storage)

    clearSentComposerDraft(scope, message, storage)
    expect(partsToText(restoreComposerDraft(scope, [], storage))).toBe(' sent text new edit')

    storeComposerDraft(scope, parts, storage)
    clearSentComposerDraft(scope, message, storage)
    expect(storage.getItem(draftKey(scope))).toBeNull()
  })

  it('prefers an explicit recovery draft over a stored draft', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    storeComposerDraft(scope, [createTextPart('stored')], storage)

    // 发送失败恢复是更强的当前状态，不能被上一次浏览器草稿覆盖。
    expect(
      partsToText(
        restoreComposerDraft(scope, [createTextPart('recovered')], storage),
      ),
    ).toBe('recovered')
    expect(partsToText(restoreComposerDraft(scope, [], storage))).toBe('stored')
  })

  it('fails closed and removes malformed persisted drafts', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    storage.setItem(
      draftKey(scope),
      '{"parts":[{"type":"resource","blobId":"b","name":"n","unknown":true}]}',
    )

    expect(restoreComposerDraft(scope, [], storage)).toEqual([])
    expect(storage.getItem(draftKey(scope))).toBeNull()
  })

  it('fails closed and removes persisted drafts with unknown fields', () => {
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    storage.setItem(
      draftKey(scope),
      '{"parts":[],"extra":1}',
    )

    expect(restoreComposerDraft(scope, [], storage)).toEqual([])
    expect(storage.getItem(draftKey(scope))).toBeNull()
  })

  it('stores and restores unknown uploads metadata without storing File bytes', () => {
    // 测试意图：验证未知结果下的 upload 元数据能够与现有 composer draft scope 绑定持久化，reload 后可完整恢复
    const storage = new MemoryStorage()
    const scope = 'thread:t1'
    const unknownUpload = {
      localId: 'loc-1',
      uploadId: 'up-1',
      filename: 'image.png',
      mediaType: 'image/png',
      sizeBytes: 1024,
      sha256: 'abc123',
      imageTier: '1080P' as const,
    }

    storeUnknownUploads(scope, [unknownUpload], storage)
    expect(loadUnknownUploads(scope, storage)).toEqual([unknownUpload])
  })

  it('fails closed on storage quota exceeded or write errors and preserves existing data', () => {
    // 测试意图：验证存储满额或写入异常时 fail closed 抛出错误，阻止上层继续发送，且不误删已有数据
    const storage = new MemoryStorage()
    const scope = 'thread:t-quota'
    const existing = {
      localId: 'loc-0',
      uploadId: 'up-0',
      filename: 'old.png',
      mediaType: 'image/png',
      sizeBytes: 100,
      sha256: 'h0',
    }
    storeUnknownUploads(scope, [existing], storage)

    // 模拟配额满
    storage.setItem = () => {
      const err = new DOMException('The quota has been exceeded.', 'QuotaExceededError')
      throw err
    }

    const nextUpload = {
      localId: 'loc-1',
      uploadId: 'up-1',
      filename: 'new.png',
      mediaType: 'image/png',
      sizeBytes: 200,
      sha256: 'h1',
    }

    expect(() => persistPendingUnknownUpload(scope, nextUpload, storage)).toThrow(
      'The quota has been exceeded.',
    )
    // 恢复正常 setItem 检查旧数据未被 removeItem 误删
    storage.setItem = (key, val) => storage['values'].set(key, val)
    expect(loadUnknownUploads(scope, storage)).toEqual([existing])
  })

  it('throws on readback verification mismatch', () => {
    // 测试意图：验证写入后若 readback 读回内容不匹配时 fail-closed 抛错
    const storage = new MemoryStorage()
    const scope = 'thread:t-readback'
    storage.getItem = () => 'corrupted-readback'

    expect(() =>
      storeUnknownUploads(
        scope,
        [
          {
            localId: 'loc-1',
            uploadId: 'up-1',
            filename: 'test.png',
            mediaType: 'image/png',
            sizeBytes: 10,
            sha256: 'h',
          },
        ],
        storage,
      ),
    ).toThrow('readback verification failed')
  })

  it('atomically merges and removes single identity without dropping other pending unknown uploads', () => {
    // 测试意图：验证多附件场景下按 identity 原子更新与移除，一个完成绝不误删其他未知附件
    const storage = new MemoryStorage()
    const scope = 'thread:multi'

    const uploadA = {
      localId: 'loc-a',
      uploadId: 'up-a',
      filename: 'a.png',
      mediaType: 'image/png',
      sizeBytes: 100,
      sha256: 'ha',
      originalWidth: 200,
      originalHeight: 100,
      storedWidth: 200,
      storedHeight: 100,
    }
    const uploadB = {
      localId: 'loc-b',
      uploadId: 'up-b',
      filename: 'b.png',
      mediaType: 'image/png',
      sizeBytes: 200,
      sha256: 'hb',
    }

    persistPendingUnknownUpload(scope, uploadA, storage)
    persistPendingUnknownUpload(scope, uploadB, storage)

    expect(loadUnknownUploads(scope, storage)).toEqual([uploadA, uploadB])

    // 仅移除 uploadA
    removeStoredUnknownUpload(scope, 'loc-a', storage)
    expect(loadUnknownUploads(scope, storage)).toEqual([uploadB])
  })
})
