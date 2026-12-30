import { act, renderHook } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { useComposerSubmissionSettle } from '@/features/thread/runtime/thread-panel/useComposerSubmissionSettle'
import {
  createAttachmentPart,
  createTextPart,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import type { AttachmentUpload } from '@/features/thread/composer'

function upload(localId: string, overrides: Partial<AttachmentUpload> = {}): AttachmentUpload {
  return {
    localId,
    receiptId: `receipt-${localId}`,
    filename: `${localId}.txt`,
    mediaType: 'text/plain',
    sizeBytes: 1,
    status: 'ready',
    progress: 1,
    previewUrl: null,
    detached: false,
    ...overrides,
  }
}

function renderSettle() {
  const markDetached = vi.fn()
  const releaseUpload = vi.fn()
  const rendered = renderHook(
    ({ parts, pending, uploads }: {
      parts: ComposerPart[]
      pending: boolean
      uploads: AttachmentUpload[]
    }) => useComposerSubmissionSettle({
      parts,
      pending,
      uploads,
      markDetached,
      releaseUpload,
    }),
    {
      initialProps: {
        parts: [] as ComposerPart[],
        pending: false,
        uploads: [] as AttachmentUpload[],
      },
    },
  )
  function begin(draft: ComposerPart[], uploads: AttachmentUpload[]) {
    rendered.rerender({ parts: draft, pending: false, uploads })
    act(() => {
      rendered.result.current.commit(draft)
      rendered.rerender({ parts: draft, pending: true, uploads })
    })
  }
  return { ...rendered, begin, markDetached, releaseUpload }
}

describe('useComposerSubmissionSettle', () => {
  it('detaches only the uploads referenced by the submitted draft', () => {
    const { begin, rerender, markDetached } = renderSettle()
    const uploads = [
      upload('local-1'),
      upload('local-2'),
      upload('local-3'),
    ]
    const draft = [
      createTextPart('keep'),
      createAttachmentPart('local-1', 'a.txt'),
      createAttachmentPart('local-3', 'c.txt'),
    ]

    begin(draft, uploads)
    rerender({ parts: [], pending: true, uploads })

    expect(markDetached).toHaveBeenCalledWith(new Set(['local-1', 'local-3']), true)
  })

  it('detaches submitted uploads while waiting for the send result', () => {
    const { begin, rerender, markDetached, releaseUpload } = renderSettle()
    const draft = [createTextPart('hello'), createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]

    begin(draft, uploads)
    rerender({ parts: [], pending: true, uploads })

    expect(markDetached).toHaveBeenCalledWith(new Set(['local-1']), true)
    expect(releaseUpload).not.toHaveBeenCalled()
  })

  it('keeps uploads detached while the draft is edited instead of restored', () => {
    const { begin, rerender, markDetached, releaseUpload } = renderSettle()
    const draft = [createTextPart('hello'), createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]

    begin(draft, uploads)
    rerender({ parts: [], pending: true, uploads })
    rerender({ parts: [createTextPart('edited')], pending: true, uploads })

    expect(markDetached).toHaveBeenLastCalledWith(new Set(['local-1']), true)
    expect(releaseUpload).not.toHaveBeenCalled()
  })

  it('re-mounts submitted uploads when a failed send restores the local draft', () => {
    const { begin, rerender, markDetached, releaseUpload } = renderSettle()
    const draft = [createTextPart('keep'), createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]

    begin(draft, uploads)
    rerender({ parts: [], pending: true, uploads })
    expect(markDetached).toHaveBeenLastCalledWith(new Set(['local-1']), true)

    // 失败恢复：parts 回到提交快照 => 上传条目重新挂载。
    rerender({ parts: draft, pending: false, uploads })
    expect(markDetached).toHaveBeenLastCalledWith(new Set(['local-1']), false)
    expect(releaseUpload).not.toHaveBeenCalled()
  })

  it('releases detached uploads when the pending submission settles successfully', () => {
    const { begin, rerender, markDetached, releaseUpload } = renderSettle()
    const draft = [createTextPart('hello'), createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]
    const detachedUploads = [upload('local-1', { detached: true })]
    begin(draft, uploads)
    rerender({ parts: [], pending: true, uploads: detachedUploads })
    rerender({ parts: [], pending: false, uploads: detachedUploads })

    // 结果确定且草稿未恢复 => 发送成功：释放全部挂起条目并结束提交周期。
    expect(releaseUpload).toHaveBeenCalledWith('local-1')
    expect(markDetached).toHaveBeenLastCalledWith(new Set(['local-1']), true)
  })

  it('keeps retry attachments through edits and releases them when acceptance clears the editor', () => {
    const { begin, rerender, markDetached, releaseUpload } = renderSettle()
    const draft = [createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]
    begin(draft, uploads)
    const edited = [...draft, createTextPart('edited')]
    rerender({ parts: edited, pending: false, uploads })
    expect(markDetached).not.toHaveBeenCalled()
    expect(releaseUpload).not.toHaveBeenCalled()
    begin(edited, uploads)
    rerender({ parts: [], pending: false, uploads })
    expect(releaseUpload).toHaveBeenCalledExactlyOnceWith('local-1')
  })

  it('releases an upload if submission and clearing settle in the same render', () => {
    const { result, rerender, releaseUpload } = renderSettle()
    const draft = [createAttachmentPart('local-1', 'a.txt')]
    const uploads = [upload('local-1')]
    rerender({ parts: draft, pending: false, uploads })
    act(() => {
      result.current.commit(draft)
      rerender({ parts: [], pending: false, uploads })
    })
    expect(releaseUpload).toHaveBeenCalledExactlyOnceWith('local-1')
  })

  it('releases only unreferenced non-detached uploads outside a submission cycle', () => {
    const { rerender, markDetached, releaseUpload } = renderSettle()
    const uploads = [
      upload('keep-referenced'),
      upload('remove-me'),
      upload('keep-detached', { detached: true }),
      upload('keep-detached-referenced', { detached: true }),
    ]
    rerender({
      parts: [
        createAttachmentPart('keep-referenced', 'a.txt'),
        createAttachmentPart('keep-detached-referenced', 'b.txt'),
      ],
      pending: false,
      uploads,
    })

    expect(releaseUpload).toHaveBeenCalledTimes(1)
    expect(releaseUpload).toHaveBeenCalledWith('remove-me')
    expect(markDetached).not.toHaveBeenCalled()
  })
})
