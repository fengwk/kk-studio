import { describe, expect, it } from 'vitest'
import {
  createTextPart,
  partsToMessageContents,
} from '@/features/thread/composer/composer-parts'
import {
  cancelledInputMessageParts,
  prependCancelledMessages,
} from '@/features/thread/runtime/state/cancelled-message-parts'
import type { HarnessCancelledInputDTO } from '@/shared/api/generated/contracts'

/** Stop 回执里的 USER_MESSAGE：payload 是 canonical ThreadCommandPayload JSON。 */
function cancelledMessage(
  sequence: string,
  contents: unknown[],
  idempotencyKey = `c${sequence}`,
): HarnessCancelledInputDTO {
  return {
    sequence,
    idempotencyKey,
    type: 'USER_MESSAGE',
    payload: { message: { role: 'USER', contents } },
  }
}

describe('cancelled message composer recovery', () => {
  it('prepends ordered messages with exact boundaries and resubmittable resources', () => {
    const restored = prependCancelledMessages(
      [
        cancelledMessage('1', [{ type: 'text', text: 'first' }]),
        cancelledMessage('2', [{
          type: 'resource',
          blobId: '00000000-0000-0000-0000-000000000001',
          name: 'a.txt',
          preview: 'p',
        }]),
      ],
      [createTextPart('current')],
    )

    expect(partsToMessageContents(restored)).toEqual([
      { type: 'TEXT', text: 'first\n\n' },
      {
        type: 'RESOURCE',
        blobId: '00000000-0000-0000-0000-000000000001',
        name: 'a.txt',
        preview: 'p',
      },
      { type: 'TEXT', text: '\n\ncurrent' },
    ])
  })

  it('restores temp_file attachments as attachment path text lines', () => {
    const parts = cancelledInputMessageParts(cancelledMessage('1', [
      { type: 'text', text: 'look at this' },
      {
        type: 'temp_file',
        receiptId: '77777777-7777-4777-8777-777777777777',
        name: 'photo.png',
        relativePath: '.kk-studio/temp/e/7/photo.png',
      },
    ]))

    expect(partsToMessageContents(parts)).toEqual([
      {
        type: 'TEXT',
        text: 'look at this\nAttachment path: .kk-studio/temp/e/7/photo.png',
      },
    ])

    const fileOnly = cancelledInputMessageParts(cancelledMessage('2', [
      {
        type: 'temp_file',
        receiptId: '77777777-7777-4777-8777-777777777777',
        name: 'photo.png',
        relativePath: '.kk-studio/temp/e/7/photo.png',
      },
    ]))

    expect(partsToMessageContents(fileOnly)).toEqual([
      {
        type: 'TEXT',
        text: 'Attachment path: .kk-studio/temp/e/7/photo.png',
      },
    ])
  })

  it('keeps resource pills independent while joining adjacent text and temp_file paths with newlines', () => {
    const parts = cancelledInputMessageParts(cancelledMessage('1', [
      { type: 'text', text: 'look at this' },
      {
        type: 'temp_file',
        receiptId: '77777777-7777-4777-8777-777777777777',
        name: 'photo.png',
        relativePath: '.kk-studio/temp/e/7/photo.png',
      },
      {
        type: 'resource',
        blobId: '00000000-0000-0000-0000-000000000001',
        name: 'ref.png',
        imageTier: '720P',
      },
      { type: 'text', text: 'also check' },
      {
        type: 'temp_file',
        receiptId: '88888888-8888-4888-8888-888888888888',
        name: 'log.txt',
        relativePath: '.kk-studio/temp/e/8/log.txt',
      },
    ]))

    expect(partsToMessageContents(parts)).toEqual([
      {
        type: 'TEXT',
        text: 'look at this\nAttachment path: .kk-studio/temp/e/7/photo.png',
      },
      {
        type: 'RESOURCE',
        blobId: '00000000-0000-0000-0000-000000000001',
        name: 'ref.png',
        imageTier: '720P',
      },
      {
        type: 'TEXT',
        text: 'also check\nAttachment path: .kk-studio/temp/e/8/log.txt',
      },
    ])
  })

  it('keeps the current draft reference untouched when nothing can be restored', () => {
    const current = [createTextPart('current')]

    expect(prependCancelledMessages([], current)).toBe(current)
  })

  it('preserves unsupported durable content as deterministic editable text', () => {
    const parts = cancelledInputMessageParts(cancelledMessage('1', [
      { type: 'tool_call', toolName: 'demo', argumentsJson: '{}' },
    ]))

    expect(partsToMessageContents(parts)).toEqual([
      {
        type: 'TEXT',
        text: '{"type":"tool_call","toolName":"demo","argumentsJson":"{}"}',
      },
    ])
  })

  it('preserves malformed payload text instead of silently dropping it', () => {
    expect(partsToMessageContents(cancelledInputMessageParts({
      sequence: '1',
      idempotencyKey: 'c1',
      type: 'USER_MESSAGE',
      payload: 'not-json',
    }))).toEqual([{ type: 'TEXT', text: 'not-json' }])
  })

})
