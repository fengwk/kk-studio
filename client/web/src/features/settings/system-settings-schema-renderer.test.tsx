import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState, type ReactNode } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { SystemSettingsSchemaRenderer } from '@/features/settings/SystemSettingsSchemaRenderer'
import { problemError } from '@/shared/api/client'
import { apiFieldErrors } from '@/features/settings/system-settings-api-errors'
import { validateSystemSettingsSchema } from '@/features/settings/system-settings-schema-validation'
import {
  makeSettingsDto,
  makeSettingsSchema,
} from '@/test-support/settings-test-fixtures'
import {
  assembleSettingsUpdate,
  settingsSectionsToDraft,
  type SystemSettingsSectionsDraft,
} from '@/features/settings/system-settings-draft'
import { agentService } from '@/shared/api/agent-service'
import type { SystemSettingsDTO, SystemSettingsSchemaDTO } from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listTools: vi.fn(),
  },
}))

/** 渲染单个 section 的 schema（tab 页一次只渲染当前 section）。 */
function renderSection(schema: SystemSettingsSchemaDTO, sectionKey: string) {
  const section = schema.sections.find((candidate) => candidate.key === sectionKey)!
  return section
}

function renderRenderer(ui: ReactNode) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(<QueryClientProvider client={queryClient}>{ui}</QueryClientProvider>)
}

/**
 * schema renderer 契约测试：
 * - 每个 schema path 恰好渲染一个控件（data-settings-field-path 计数唯一）；
 * - 未知 path / 重复 path / 未知 type / 非法 metadata 会 fail closed（validation 报错）；
 * - 新增 schema field 不需要修改 renderer switch（由 metadata 驱动）。
 */
describe('system settings schema renderer', () => {
  beforeEach(() => {
    vi.mocked(agentService.listTools).mockResolvedValue([])
  })

  it('renders every schema field exactly once for every section', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer schema={schema} draft={draft} onChange={() => {}} />,
    )
    const paths = new Set<string>()
    for (const element of container.querySelectorAll('[data-settings-field-path]')) {
      const path = element.getAttribute('data-settings-field-path')!
      expect(paths.has(path)).toBe(false)
      paths.add(path)
    }
    const expectedPaths = new Set(
      schema.sections.flatMap((section) => section.groups.flatMap((group) => group.fields.map((field) => field.path))),
    )
    expect(paths).toEqual(expectedPaths)
    // custom atomic leaf（PERMISSION）渲染一次。
    expect(screen.getByText('权限规则')).toBeInTheDocument()
  })

  it('reads, edits, and clears the STUN URL list', async () => {
    const dto = makeSettingsDto()
    const schema = makeSettingsSchema()
    const mux = renderSection(schema, 'mux')
    const currentDraft: { value: SystemSettingsSectionsDraft } = {
      value: settingsSectionsToDraft(dto),
    }
    function StatefulMuxRenderer() {
      const [draft, setDraft] = useState(currentDraft.value)
      return (
        <SystemSettingsSchemaRenderer
          schema={{ sections: [mux] }}
          draft={draft}
          fieldErrors={{ 'mux.stunUrls': 'invalid STUN URL' }}
          onChange={(next) => {
            currentDraft.value = next
            setDraft(next)
          }}
        />
      )
    }

    const user = userEvent.setup()
    renderRenderer(<StatefulMuxRenderer />)
    const field = document.querySelector<HTMLElement>('[data-settings-field-path="mux.stunUrls"]')!
    const input = within(field).getByRole('textbox', { name: 'STUN 地址' })
    expect(within(field).getByText('stun:stun.cloudflare.com:3478')).toBeInTheDocument()
    expect(within(field).getByRole('alert')).toHaveTextContent('invalid STUN URL')
    expect(input).toHaveAttribute('aria-invalid', 'true')

    await user.type(input, 'stun:example.org:3478{Enter}')
    expect(within(field).getByText('stun:example.org:3478')).toBeInTheDocument()
    await user.click(within(field).getByRole('button', { name: '移除 stun:stun.cloudflare.com:3478' }))
    await user.click(within(field).getByRole('button', { name: '移除 stun:example.org:3478' }))

    expect(within(field).queryByText('stun:stun.cloudflare.com:3478')).not.toBeInTheDocument()
    expect(within(field).queryByText('stun:example.org:3478')).not.toBeInTheDocument()
    expect(assembleSettingsUpdate(currentDraft.value, dto.version).mux.stunUrls).toEqual([])
  })

  it('renders the Daemon UDP port beside STUN URLs and submits the selected port', async () => {
    const base = makeSettingsDto()
    const dto = {
      ...base,
      mux: { ...base.mux, daemonUdpPort: 34789 },
    } satisfies SystemSettingsDTO
    const draft = settingsSectionsToDraft(dto)
    const schema = makeSettingsSchema()
    expect(validateSystemSettingsSchema(schema, draft)).toBeNull()

    const currentDraft: { value: SystemSettingsSectionsDraft } = { value: draft }
    const user = userEvent.setup()
    function StatefulMuxRenderer() {
      const [current, setCurrent] = useState(currentDraft.value)
      return (
        <SystemSettingsSchemaRenderer
          schema={{ sections: [renderSection(schema, 'mux')] }}
          draft={current}
          onChange={(next) => {
            currentDraft.value = next
            setCurrent(next)
          }}
        />
      )
    }
    renderRenderer(<StatefulMuxRenderer />)
    const portField = document.querySelector<HTMLElement>('[data-settings-field-path="mux.daemonUdpPort"]')!
    const input = within(portField).getByRole('textbox', { name: 'Daemon UDP 端口' })
    expect(input).toHaveValue('34789')
    expect(input).toHaveAttribute('inputmode', 'numeric')
    expect(portField).toHaveAttribute('data-settings-min', '0')
    expect(portField).toHaveAttribute('data-settings-max', '65535')
    await user.clear(input)
    await user.type(input, '0')
    expect(assembleSettingsUpdate(currentDraft.value, dto.version).mux.daemonUdpPort).toBe(0)
  })

  it('shows a server field validation error on the matching field', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer
        schema={{ sections: [renderSection(schema, 'environment')] }}
        draft={draft}
        fieldErrors={{ 'environment.heartbeatTimeoutMillis': 'minimum is 30000 ms' }}
        onChange={() => {}}
      />,
    )
    const field = container.querySelector<HTMLInputElement>(
      '[data-settings-field-path="environment.heartbeatTimeoutMillis"] input',
    )!
    expect(field).toHaveAttribute('aria-invalid', 'true')
    expect(screen.getByRole('alert')).toHaveTextContent('minimum is 30000 ms')
  })

  it('associates validation errors with enum, integer-list and permission fields', async () => {
    const permissionError = 'tool.permission.shell pattern is required'
    const problem = await problemError(new Response(JSON.stringify({
      code: 'validation',
      errors: {
        'aiRuntime.retryBackoffStrategy': 'invalid backoff policy',
        'aiRuntime.modelHttpRetryStatusCodes': 'invalid status code',
        'tool.permission': permissionError,
      },
    }), { status: 400, headers: { 'Content-Type': 'application/problem+json' } }))
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer
        schema={{ sections: [renderSection(schema, 'aiRuntime'), renderSection(schema, 'tool')] }}
        draft={draft}
        fieldErrors={apiFieldErrors(problem)}
        onChange={() => {}}
      />,
    )
    const enumField = within(container.querySelector<HTMLElement>('[data-settings-field-path="aiRuntime.retryBackoffStrategy"]')!)
    const choice = enumField.getByRole('button', { name: '退避策略' })
    expect(choice).toHaveAttribute('aria-invalid', 'true')
    expect(choice).toHaveAccessibleDescription('invalid backoff policy')
    expect(enumField.getByRole('alert')).toHaveTextContent('invalid backoff policy')

    const listField = within(container.querySelector<HTMLElement>('[data-settings-field-path="aiRuntime.modelHttpRetryStatusCodes"]')!)
    const list = listField.getByRole('textbox')
    expect(list).toHaveAttribute('aria-invalid', 'true')
    expect(list).toHaveAccessibleDescription('invalid status code')
    expect(listField.getByRole('alert')).toHaveTextContent('invalid status code')

    const permissions = screen.getByRole('group', { name: '权限规则' })
    expect(permissions).toHaveAccessibleDescription(permissionError)
    expect(within(permissions).getByRole('alert')).toBe(screen.getByText(permissionError))
    expect(screen.getByRole('heading', { name: '工具网关' })).toBeInTheDocument()
  })

  it('renders a single section pane when given only that section', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const section = renderSection(schema, 'aiRuntime')
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer schema={{ sections: [section] }} draft={draft} onChange={() => {}} />,
    )
    const paths = [
      ...container.querySelectorAll('[data-settings-field-path]'),
    ].map((element) => element.getAttribute('data-settings-field-path'))
    expect(paths).toEqual([
      'aiRuntime.retryMaxRetries',
      'aiRuntime.retryBackoffStrategy',
      'aiRuntime.retryBaseDelayMillis',
      'aiRuntime.retryMaxDelayMillis',
      'aiRuntime.modelHttpRetryStatusCodes',
      'aiRuntime.compactionKeepRecentTokens',
      'aiRuntime.subagentMaxDepth',
      'aiRuntime.subagentMaxConcurrency',
      'aiRuntime.subagentMaxTotalConcurrency',
      'aiRuntime.jobWaitReminderMinutes',
    ])
    // 顺序与 server schema 一致。
    expect(paths![0]).toBe('aiRuntime.retryMaxRetries')
  })

  it('renders group cards without section descriptions on the pane', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const section = renderSection(schema, 'aiRuntime')
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer schema={{ sections: [section] }} draft={draft} onChange={() => {}} />,
    )
    const sectionElement = container.querySelector<HTMLElement>('[data-settings-section="aiRuntime"]')!
    expect(Array.from(sectionElement.querySelectorAll('h2'), (el) => el.textContent)).toEqual([
      '调用重试', 'HTTP 错误策略', '上下文压缩', '子 Agent 预算',
    ])
  })

  it('renders hints as already-translated text without double translation', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const section = renderSection(schema, 'aiRuntime')
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer schema={{ sections: [section] }} draft={draft} onChange={() => {}} />,
    )
    // hint 为渲染后的本地化文本，不得出现双重翻译导致的 ⟦missing: 标记。
    expect(screen.queryByText('全系统所有会话中同时运行的子 Agent 任务总数上限。设为 0 表示不设全局上限。')).not.toBeInTheDocument()
    fireEvent.focus(screen.getByRole('button', { name: '帮助：全局最大并发' }))
    expect(screen.getByText('全系统所有会话中同时运行的子 Agent 任务总数上限。设为 0 表示不设全局上限。')).toBeInTheDocument()
    expect(container.textContent).not.toContain('⟦missing:')
  })

  it('fail-closes on a duplicate field path', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    schema.sections[0]!.groups[1]!.fields.push(schema.sections[0]!.groups[1]!.fields[0]!)
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/duplicate settings schema field/)
  })

  it('fail-closes on an unknown field path', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    schema.sections[0]!.groups[1]!.fields[0]!.path = 'aiRuntime.compactionKeepRecentTokens.bogus'
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/unknown system settings draft path/)
  })

  it('fail-closes on an unknown field type', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    ;(schema.sections[0]!.groups[1]!.fields[0] as { type: string }).type = 'SECRET'
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/invalid settings schema field/)
  })

  it('fail-closes when a schema path is missing from the draft', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    schema.sections[0]!.groups[0]!.fields.splice(1, 1)
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(
      /settings schema field paths do not match the editable draft/,
    )
  })

  it('fail-closes on non-finite or inverted min/max bounds', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const field = schema.sections[0]!.groups[1]!.fields[0]!
    field.min = 1.5
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/invalid settings schema bounds/)
    field.min = null
    field.max = 2.5
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/invalid settings schema bounds/)
    field.min = 10
    field.max = 5
    expect(validateSystemSettingsSchema(schema, draft)).toMatch(/invalid settings schema bounds/)
  })

  it('renders metadata-driven min/max/options/nullable on primitives', () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const storageMedia = renderSection(schema, 'storageMedia')
    const backendNetwork = renderSection(schema, 'backendNetwork')
    const { container } = renderRenderer(
      <SystemSettingsSchemaRenderer
        schema={{ sections: [storageMedia, backendNetwork] }}
        draft={draft}
        onChange={() => {}}
      />,
    )
    const quality = container.querySelector('[data-settings-field-path="storageMedia.thumbnailQuality"]')!
    expect(quality.getAttribute('data-settings-min')).toBe('1')
    expect(quality.getAttribute('data-settings-max')).toBe('100')
    const uploadExpires = container.querySelector('[data-settings-field-path="storageMedia.uploadExpiresSeconds"]')!
    expect(uploadExpires.getAttribute('data-settings-min')).toBe('1')
    expect(uploadExpires.getAttribute('data-settings-max')).toBeNull()
    const nullableProxy = container.querySelector('[data-settings-field-path="backendNetwork.proxyUrl"]')!
    expect(nullableProxy.getAttribute('data-settings-nullable')).toBe('true')
    const enumField = container.querySelector('[data-settings-field-path="aiRuntime.retryBackoffStrategy"]')
    // 非当前 section 不渲染。
    expect(enumField).toBeNull()
  })

  it('writes through the single get/set-by-path point', async () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const section = renderSection(schema, 'aiRuntime')
    const savedDrafts: typeof draft[] = []
    function StatefulHarness() {
      const [current, setCurrent] = useState(draft)
      return (
        <SystemSettingsSchemaRenderer
          schema={{ sections: [section] }}
          draft={current}
          onChange={(next) => {
            savedDrafts.push(next)
            setCurrent(next)
          }}
        />
      )
    }
    renderRenderer(<StatefulHarness />)
    const user = userEvent.setup()
    const field = screen.getByLabelText('基础延迟（毫秒）')
    await user.clear(field)
    await user.type(field, '3000')
    expect(field).toHaveValue('3000')
    const next = savedDrafts.at(-1)!
    expect(next.aiRuntime.retryBaseDelayMillis).toBe('3000')
    // 未触碰字段保持原值。
    expect(next.aiRuntime.retryMaxDelayMillis).toBe('60000')
  })

  it('supports roundtrip editing of INTEGER_LIST field via TagInput and serializes into settings update', async () => {
    const schema = makeSettingsSchema()
    const draft = settingsSectionsToDraft(makeSettingsDto())
    const section = renderSection(schema, 'aiRuntime')
    const savedDrafts: SystemSettingsSectionsDraft[] = []

    function StatefulHarness() {
      const [current, setCurrent] = useState(draft)
      return (
        <SystemSettingsSchemaRenderer
          schema={{ sections: [section] }}
          draft={current}
          onChange={(next) => {
            savedDrafts.push(next)
            setCurrent(next)
          }}
        />
      )
    }

    renderRenderer(<StatefulHarness />)
    const user = userEvent.setup()

    // Status code chips are initially rendered
    expect(screen.getByText('408')).toBeInTheDocument()
    expect(screen.getByText('429')).toBeInTheDocument()
    expect(screen.getByText('500')).toBeInTheDocument()

    // Remove 502
    const remove502 = screen.getByLabelText('移除 502')
    await user.click(remove502)

    const updatedDraft1 = savedDrafts.at(-1)!
    expect(updatedDraft1.aiRuntime.modelHttpRetryStatusCodes).toEqual([408, 429, 500, 503, 504])

    // Add 520 via keyboard input
    const tagInputField = screen.getByLabelText('重试 HTTP 状态码')
    await user.type(tagInputField, '520{enter}')

    const updatedDraft2 = savedDrafts.at(-1)!
    expect(updatedDraft2.aiRuntime.modelHttpRetryStatusCodes).toEqual([408, 429, 500, 503, 504, 520])

    // Assemble settings update roundtrip
    const update = assembleSettingsUpdate(updatedDraft2, '0')
    expect(update.aiRuntime.modelHttpRetryStatusCodes).toEqual([408, 429, 500, 503, 504, 520])
  })

})
