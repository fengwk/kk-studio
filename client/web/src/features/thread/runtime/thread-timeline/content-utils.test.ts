import { describe, expect, it } from 'vitest'
import {
  contentText,
  formatCompactTokens,
  formatJsonContent,
  numberField,
  resourceAttachmentType,
  toResourceAttachment,
} from '@/features/thread/runtime/thread-timeline/content-utils'

describe('contentText', () => {
  it('projects text and serializes every JSON value shape safely', () => {
    expect(contentText({ type: 'text', text: 'plain' })).toBe('plain')
    expect(contentText({ type: 'json', json: '{"ok":true}' })).toBe('{"ok":true}')
    expect(contentText({ type: 'json', json: { ok: true } })).toBe('{"ok":true}')
    expect(contentText({ type: 'json', json: null })).toBe('')
    expect(contentText({ type: 'json', json: 42 })).toBe('42')
    expect(contentText({ type: 'unknown', text: 'ignored' })).toBe('')

    const circular: Record<string, unknown> = {}
    circular.self = circular
    expect(contentText({ type: 'json', json: circular })).toBe('')
  })
})

it('formats JSON nodes without reinterpreting string scalars as nested JSON', () => {
  // A string node that looks like an object must remain a string, unlike an object node.
  expect(formatJsonContent('{"ok":true}')).toBe('"{\\"ok\\":true}"')
  expect(formatJsonContent({ ok: true })).toBe('{\n  "ok": true\n}')
})

describe('toResourceAttachment', () => {
  it('projects the lowercase durable blob resource emitted by the runtime codec', () => {
    expect(
      toResourceAttachment({
        type: 'resource',
        fileToken: '00000000-0000-0000-0000-000000000001',
        name: 'result.txt',
        preview: 'excerpt',
      }),
    ).toEqual([
      {
        type: 'file',
        name: 'result.txt',
        mime: '',
        data: '',
        fileToken: '00000000-0000-0000-0000-000000000001',
        preview: 'excerpt',
        size: null,
      },
    ])
  })

  it('projects a transient resource reference with its content identity', () => {
    expect(
      toResourceAttachment({
        type: 'resource',
        uri: 'https://example.test/result.json',
        mediaType: 'application/json',
        name: 'result.json',
        size: 12,
        sha256: 'a'.repeat(64),
      }),
    ).toEqual([
      {
        type: 'file',
        name: 'result.json',
        mime: 'application/json',
        data: 'https://example.test/result.json',
        preview: undefined,
        size: 12,
        sha256: 'a'.repeat(64),
      },
    ])
  })

  it('rejects malformed durable and transient resource shapes', () => {
    expect(
      toResourceAttachment({
        type: 'resource',
        fileToken: '00000000-0000-0000-0000-000000000001',
        name: '',
      }),
    ).toEqual([])
    expect(toResourceAttachment({ type: 'resource', fileToken: '123', name: 'x.png' })).toEqual([])
    // Content type 由 codec 写为小写 `resource`；大写变体不是合法投影，按未知类型丢弃。
    expect(toResourceAttachment({ type: 'RESOURCE', fileToken: '00000000-0000-0000-0000-000000000001', name: 'x.png' })).toEqual([])
    expect(toResourceAttachment({ type: 'unknown', uri: 'https://example.test/x' })).toEqual([])
    expect(toResourceAttachment({ type: 'resource', uri: '' })).toEqual([])
  })
})

describe('resource helpers', () => {
  it('classifies every supported media family', () => {
    expect(resourceAttachmentType('image/png')).toBe('image')
    expect(resourceAttachmentType('audio/mpeg')).toBe('audio')
    expect(resourceAttachmentType('video/mp4')).toBe('video')
    expect(resourceAttachmentType('application/pdf')).toBe('file')
  })

  it('reads finite numeric and numeric-string fields while clamping negatives', () => {
    expect(numberField({ size: 5 }, 'size')).toBe(5)
    expect(numberField({ size: -5 }, 'size')).toBe(0)
    expect(numberField({ size: '7' }, 'size')).toBe(7)
    expect(numberField({ size: '-7' }, 'size')).toBe(0)
    expect(numberField({ size: 'bad', sizeBytes: '9' }, 'size', 'sizeBytes')).toBe(9)
    expect(numberField({ size: Number.NaN, sizeBytes: {} }, 'size', 'sizeBytes')).toBe(0)
    expect(numberField({}, 'size')).toBe(0)
  })

  it('formats every compact-token range', () => {
    expect(formatCompactTokens(Number.NaN)).toBe('0')
    expect(formatCompactTokens(0)).toBe('0')
    expect(formatCompactTokens(500)).toBe('500')
    expect(formatCompactTokens(1500)).toBe('1.5k')
    expect(formatCompactTokens(15_000)).toBe('15k')
    expect(formatCompactTokens(2_500_000)).toBe('2.5M')
  })
})
