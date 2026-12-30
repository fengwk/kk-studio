import { describe, expect, it } from 'vitest'
import {
  buildToolMessageView,
} from '@/features/thread/runtime/thread-panel/messages/tool-message-view'
import type { ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'

function message(
  overrides: Partial<ToolDialogueMessage> = {},
): ToolDialogueMessage {
  return {
    id: 'tool-1',
    role: 'tool',
    subjectEntryId: null,
    createdAt: 1785232800000,
    status: 'done',
    phase: 'call',
    contents: [],
    toolCallId: 'call-1',
    toolName: 'read',
    rendererKey: 'read',
    arguments: '{"path":"/app"}',
    ...overrides,
  }
}

function withContents(text: string): Partial<ToolDialogueMessage> {
  return { contents: [{ type: 'text', text }] }
}

/** 宿主 shell 看到的结果内容；调用/结果合并规则只经由此单一入口验证。 */
function viewContents(message: ToolDialogueMessage, result?: ToolDialogueMessage) {
  return buildToolMessageView({ message, result, hasCallRecordRenderer: false }).contents
}

describe('buildToolMessageView', () => {
  it('combines call/result facts and exposes contents for the shared shell', () => {
    const view = buildToolMessageView({
      message: message({ status: 'streaming' }),
      result: message({
        id: 'tool-result',
        phase: 'result',
        status: 'error',
        ...withContents('read failed'),
      }),
      hasCallRecordRenderer: false,
    })

    expect(view.errorText).toBeUndefined()
    expect(view.hasError).toBe(true)
    expect(view.contents).toEqual([{ type: 'text', text: 'read failed' }])
    // 折叠后正文隐藏，失败摘要由宿主单独渲染，绝不随正文消失。
  })

  it('keeps the ordered contents instead of flattening text and attachments', () => {
    const view = buildToolMessageView({
      message: message({
        phase: 'result',
        ...withContents(''),
        contents: [
          { type: 'text', text: 'before' },
          {
            type: 'resource',
            attachment: {
              type: 'image',
              name: 'shot.png',
              mime: 'image/png',
              data: 'data:image/png;base64,AAA',
            },
          },
          { type: 'text', text: 'after' },
          { type: 'json', value: '{"ok":true}' },
        ],
      }),
      hasCallRecordRenderer: false,
    })

    expect(view.contents.map((content) => content.type))
      .toEqual(['text', 'resource', 'text', 'json'])
  })

  it('distinguishes model argument streaming from a durable call awaiting execution', () => {
    const argumentsJson = JSON.stringify({
      path: 'App.java',
      edits: [{
        old_string: 'one\ntwo\nthree\nfour\nfive\nsix',
        new_string: 'ONE\nTWO\nTHREE\nFOUR\nFIVE\nSIX',
      }],
    })
    const streaming = buildToolMessageView({
      message: message({
        toolName: 'edit',
        rendererKey: 'edit',
        arguments: argumentsJson,
        status: 'streaming',
        subjectEntryId: null,
      }),
      hasCallRecordRenderer: false,
    })
    const durable = buildToolMessageView({
      message: message({
        toolName: 'edit',
        rendererKey: 'edit',
        arguments: argumentsJson,
        status: 'streaming',
        subjectEntryId: 'assistant-1',
      }),
      hasCallRecordRenderer: false,
    })

    // subjectEntryId 只在 durable call 上存在，能稳定区分参数流与执行等待态。
    expect(streaming.argumentsStreaming).toBe(true)
    expect(durable.argumentsStreaming).toBe(false)
    expect(streaming.preview).toMatchObject({ kind: 'edit', mode: 'input' })
    expect(durable.preview).toMatchObject({ kind: 'edit', mode: 'preparing' })
  })

  it('exposes the call body only for tools that move parameters below the header', () => {
    const write = buildToolMessageView({
      message: message({
        toolName: 'write',
        rendererKey: 'write',
        arguments: '{"path":"a.txt","content":"hello"}',
      }),
      hasCallRecordRenderer: false,
    })
    const task = buildToolMessageView({
      message: message({
        toolName: 'task',
        rendererKey: 'task',
        arguments: '{"subagent_type":"explorer","prompt":"inspect"}',
      }),
      hasCallRecordRenderer: true,
    })
    const taskWithoutRenderer = buildToolMessageView({
      message: message({
        toolName: 'task',
        rendererKey: 'task',
        arguments: '{"subagent_type":"explorer","prompt":"inspect"}',
      }),
      hasCallRecordRenderer: false,
    })
    const read = buildToolMessageView({
      message: message({ arguments: '{"path":"/app"}' }),
      hasCallRecordRenderer: false,
    })

    expect(write.preview).toMatchObject({ kind: 'write', path: 'a.txt', content: 'hello' })
    expect(write.hasCallRecordBody).toBe(false)
    expect(task.hasCallRecordBody).toBe(true)
    // 没有 renderer 时 task 正文无法渲染，不能伪装成可折叠正文。
    expect(taskWithoutRenderer.hasCallRecordBody).toBe(false)
    // read 的参数留在 Header，正文只承载结果。
    expect(read.preview).toBeNull()
    expect(read.hasCallRecordBody).toBe(false)
  })

  it('treats an empty argument object as no call body', () => {
    const view = buildToolMessageView({
      message: message({
        toolName: 'task',
        rendererKey: 'task',
        arguments: ' {} ',
      }),
      hasCallRecordRenderer: true,
    })

    expect(view.hasCallRecordBody).toBe(false)
  })

  it('prefers durable result contents over a stale streaming partial', () => {
    const call = message({
      status: 'streaming',
      partialContents: [{ type: 'text', text: 'streaming partial' }],
    })
    expect(viewContents(call)).toEqual([
      { type: 'text', text: 'streaming partial' },
    ])

    const result = message({ id: 'r', phase: 'result', ...withContents('final') })
    expect(viewContents(call, result)).toEqual([{ type: 'text', text: 'final' }])
    // result 存在但内容为空时也不回退旧 partial（避免旧 partial 盖过终态错误）。
    const emptyResult = message({ id: 'r2', phase: 'result', contents: [] })
    expect(viewContents(call, emptyResult)).toEqual([])
  })

  it('keeps execution output streaming after the call entry is durable', () => {
    // 调用已持久化不代表日志结束；最终结果出现后才关闭尾部跟随。
    const call = message({
      toolName: 'shell',
      rendererKey: 'shell',
      subjectEntryId: 'assistant-1',
      status: 'streaming',
      partialContents: [{ type: 'text', text: 'running' }],
    })
    const streaming = buildToolMessageView({
      message: call,
      hasCallRecordRenderer: false,
    })
    expect(streaming.argumentsStreaming).toBe(false)

    const completed = buildToolMessageView({
      message: call,
      result: message({
        phase: 'result',
        subjectEntryId: 'tool-result-1',
        status: 'done',
        ...withContents('completed'),
      }),
      hasCallRecordRenderer: false,
    })
    expect(completed.contents).toEqual([{ type: 'text', text: 'completed' }])
  })

  it('drops the stale partial error once a durable result exists', () => {
    const call = message({ status: 'streaming' })
    const view = buildToolMessageView({
      message: call,
      result: message({
        id: 'r',
        phase: 'result',
        status: 'streaming',
        partialErrorText: 'ignored partial error',
      }),
      hasCallRecordRenderer: false,
    })

    expect(view.errorText).toBeUndefined()
  })

  it('keeps a streaming partial error visible before the durable result arrives', () => {
    const view = buildToolMessageView({
      message: message({ status: 'streaming', partialErrorText: 'partial failed' }),
      hasCallRecordRenderer: false,
    })

    expect(view.errorText).toBe('partial failed')
    expect(view.hasError).toBe(true)
  })
})
