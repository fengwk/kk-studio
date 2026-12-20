import { describe, expect, it } from 'vitest'
import {
  loadUnknownUploads,
  persistPendingUnknownUpload,
  removeStoredUnknownUpload,
  storeUnknownUploads,
} from '@/features/thread/composer/composer-draft'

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

describe('composer unknown upload storage', () => {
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
