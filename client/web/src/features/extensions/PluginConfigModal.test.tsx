import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { PluginConfigModal } from './PluginConfigModal'
import { ApiError, request } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'
import type {
  PluginConfigurationUpdateRequestDTO,
  PluginDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const sampleSchema = {
  type: 'object',
  description: 'Demo config schema',
  properties: {
    enabled: { type: 'boolean', description: 'Enable switch' },
    bigInt: { type: 'integer', description: 'Large integer' },
    decimal: { type: 'number', description: 'Exact decimal' },
    exp: { type: 'number', description: 'Large exponent' },
    mode: {
      type: 'string',
      description: 'Running mode',
      enum: ['FAST', 'THOROUGH'],
    },
    siteName: { type: 'string', description: 'Site identifier' },
    tags: { type: 'array', items: { type: 'string' }, description: 'Tags list' },
    nested: {
      type: 'object',
      description: 'Nested networking',
      properties: {
        host: { type: 'string', description: 'Host address' },
      },
      required: ['host'],
      additionalProperties: false,
    },
  },
  required: [],
  additionalProperties: false,
}

/** wire 上的配置原文：大整数、带 scale 的小数与超范围指数都必须按原词法往返。 */
const sampleValuesJson =
  '{"enabled":true,"bigInt":9007199254740993123456789,"decimal":1.230000,"exp":1E+1000,"mode":"FAST","siteName":"MySite","tags":["a","b"],"nested":{"host":"127.0.0.1"}}'

const samplePlugin: PluginDTO = {
  pluginId: 'demo-plugin',
  name: 'Demo Plugin',
  pluginVersion: '1.0.0',
  authKind: {
    type: 'STATIC_KEY',
    secretField: 'apiKey',
  },
  status: 'CONNECTED',
  region: null,
  expiresAt: null,
  nextRefreshAt: null,
  lastRefreshedAt: null,
  lastRefreshError: null,
  configuration: {
    version: '3',
    credentialContextFields: [],
    valuesJson: sampleValuesJson,
    valuesSchema: sampleSchema,
    defaults: { enabled: true },
    secrets: {
      apiKey: {
        description: 'Demo API Token',
        configured: true,
      },
    },
  },
  appliedVersion: '3',
  connectionCheckSupported: false,
  pluginToolNames: ['search'],
  applicationError: null,
}

/** 断言一次配置保存提交：路由、路径身份与请求体。 */
function expectSaved(body: Record<string, unknown>) {
  expect(request).toHaveBeenCalledWith(
    'PUT /api/me/plugins/{pluginId}/configuration',
    expect.objectContaining({
      path: { pluginId: 'demo-plugin' },
      body: expect.objectContaining(body),
    }),
  )
}

/** 读取最近一次配置保存的请求体。 */
function savedPayload(call = 0): PluginConfigurationUpdateRequestDTO {
  const args = vi.mocked(request).mock.calls[call][1] as {
    body: PluginConfigurationUpdateRequestDTO
  }
  return args.body
}

describe('PluginConfigModal', () => {
  let queryClient: QueryClient
  const onClose = vi.fn()
  const onSuccess = vi.fn()

  beforeEach(() => {
    vi.resetAllMocks()
    queryClient = new QueryClient({
      defaultOptions: { mutations: { retry: false } },
    })
  })

  function renderModal(plugin: PluginDTO = samplePlugin) {
    return render(
      <QueryClientProvider client={queryClient}>
        <PluginConfigModal plugin={plugin} onClose={onClose} onSuccess={onSuccess} />
      </QueryClientProvider>,
    )
  }

  // Metadata, not plugin-specific names, identifies the target and scopes consent to that intent.
  it('requires fresh consent when the metadata-defined target changes, even with a replacement secret', async () => {
    const user = userEvent.setup()
    const plugin = {
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        credentialContextFields: ['siteName'],
        secrets: {
          ...samplePlugin.configuration.secrets,
          accountKey: { description: 'Account key', configured: true },
        },
      },
    }
    vi.mocked(request).mockResolvedValue(plugin)
    renderModal(plugin)
    const target = screen.getByRole('textbox', { name: 'siteName' })
    const save = screen.getByRole('button', { name: '保存配置' })
    const consent = () => screen.getByRole('checkbox', { name: '我确认清除原先保存的凭据' })

    fireEvent.change(target, { target: { value: 'synthetic-target-a' } })
    expect(save).toBeDisabled()
    await user.click(save)
    expect(request).not.toHaveBeenCalled()
    await user.click(consent())
    fireEvent.change(target, { target: { value: 'synthetic-target-b' } })
    fireEvent.change(target, { target: { value: 'synthetic-target-a' } })
    expect(consent()).not.toBeChecked()
    expect(save).toBeDisabled()

    await user.click(screen.getByRole('button', { name: 'Operation for apiKey' }))
    await user.click(screen.getByRole('option', { name: '设置新值' }))
    await user.type(screen.getByLabelText('New secret for apiKey'), 'synthetic-replacement')
    expect(screen.getByText('将清除且未重新录入的凭据字段：accountKey')).toBeInTheDocument()
    expect(screen.getByRole('dialog')).not.toHaveTextContent('synthetic-replacement')
    expect(save).toBeDisabled()
    await user.click(consent())
    await user.click(save)
    expect(savedPayload().confirmCredentialReset).toBe(true)
    expect(savedPayload().secretPatch).toEqual({
      apiKey: { operation: 'SET', value: 'synthetic-replacement' },
      accountKey: { operation: 'KEEP' },
    })
  })

  it('does not require consent for unrelated edits or when no credentials are stored', async () => {
    const user = userEvent.setup()
    const configuration = { ...samplePlugin.configuration, credentialContextFields: ['siteName'] }
    const { unmount } = renderModal({ ...samplePlugin, configuration })
    fireEvent.change(screen.getByRole('textbox', { name: 'decimal' }), { target: { value: '2.5' } })
    expect(screen.queryByRole('checkbox', { name: '我确认清除原先保存的凭据' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '保存配置' })).toBeEnabled()
    unmount()

    const plugin = {
      ...samplePlugin,
      configuration: {
        ...configuration,
        secrets: { apiKey: { description: 'Demo API Token', configured: false } },
      },
    }
    vi.mocked(request).mockResolvedValue(plugin)
    renderModal(plugin)
    fireEvent.change(screen.getByRole('textbox', { name: 'siteName' }), { target: { value: 'synthetic-target' } })
    expect(screen.queryByRole('checkbox', { name: '我确认清除原先保存的凭据' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expect(savedPayload()).not.toHaveProperty('confirmCredentialReset')
  })

  it('renders form schema correctly with preserved number tokens and secrets status', () => {
    renderModal()

    expect(screen.getByText('配置插件：Demo Plugin')).toBeInTheDocument()
    expect(screen.queryByText('普通配置')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '未设置 enabled' })).not.toBeInTheDocument()

    const enabledSwitch = screen.getByRole('switch', { name: 'enabled' })
    expect(enabledSwitch).toBeChecked()

    // 数字按原文 token 渲染，绝不经过 JS number
    expect(screen.getByRole('textbox', { name: 'bigInt' })).toHaveValue('9007199254740993123456789')
    expect(screen.getByRole('textbox', { name: 'decimal' })).toHaveValue('1.230000')
    expect(screen.getByRole('textbox', { name: 'exp' })).toHaveValue('1E+1000')

    // Text inputs and nested objects
    expect(screen.getByRole('textbox', { name: 'siteName' })).toHaveValue('MySite')
    expect(screen.getByRole('textbox', { name: 'host' })).toHaveValue('127.0.0.1')

    // Array container rendered from the same raw JSON text
    expect(
      (screen.getByRole('textbox', { name: 'tags' }) as HTMLTextAreaElement).value.replace(
        /\s+/g,
        '',
      ),
    ).toBe('["a","b"]')

    // Secrets section
    const secretItem = screen.getByTestId('secret-item-apiKey')
    expect(within(secretItem).getByText('apiKey')).toBeInTheDocument()
    expect(within(secretItem).getByText('Demo API Token')).toBeInTheDocument()
    expect(within(secretItem).getByText('已配置')).toBeInTheDocument()

    // 全局 mutationCache 保持为空
    expect(queryClient.getMutationCache().getAll()).toHaveLength(0)
  })

  it('renders defaults for omitted dynamic object, raw array, and structured array and seeds defaults on edit', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue({
      ...samplePlugin,
      configuration: { ...samplePlugin.configuration, version: '4' },
    })
    const pluginWithContainerDefaults: PluginDTO = {
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesSchema: {
          type: 'object',
          properties: {
            meta: { type: 'object', properties: {}, required: [], additionalProperties: true },
            tags: { type: 'array', items: { type: 'string' } },
            entries: {
              type: 'array',
              items: {
                type: 'object',
                properties: {
                  id: { type: 'string' },
                  label: { type: 'string' },
                },
                required: ['id'],
                additionalProperties: false,
              },
            },
          },
          required: [],
          additionalProperties: false,
        },
        defaults: {
          meta: { env: 'prod' },
          tags: ['alpha', 'beta'],
          entries: [{ id: 'preset-1', label: 'Preset One' }],
        },
        valuesJson: '{}',
      },
    }

    renderModal(pluginWithContainerDefaults)
    expect((screen.getByRole('textbox', { name: 'meta' }) as HTMLTextAreaElement).value).toBe('{"env":"prod"}')
    expect((screen.getByRole('textbox', { name: 'tags' }) as HTMLTextAreaElement).value).toBe('["alpha","beta"]')
    const presetItem = screen.getByRole('group', { name: 'entries[0]' })
    expect(within(presetItem).getByRole('textbox', { name: 'id' })).toHaveValue('preset-1')
    expect(within(presetItem).getByRole('textbox', { name: 'label' })).toHaveValue('Preset One')

    await user.click(screen.getByRole('button', { name: '添加 entries 条目' }))
    expect(screen.getByRole('group', { name: 'entries[0]' })).toBeInTheDocument()
    expect(screen.getByRole('group', { name: 'entries[1]' })).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(request).toHaveBeenCalledTimes(1))
    const payload = vi.mocked(request).mock.calls[0]![1] as { body: PluginConfigurationUpdateRequestDTO }
    expect(JSON.parse(payload.body.valuesJson)).toEqual({
      entries: [
        { id: 'preset-1', label: 'Preset One' },
        { id: '' },
      ],
    })
  })

  it('round-trips every exact number token through the editor without JSON.parse', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    await user.click(screen.getByRole('button', { name: '保存配置' }))

    await waitFor(() => {
      expect(savedPayload().valuesJson).toBe(sampleValuesJson)
    })
    expect(savedPayload().valuesJson).toContain('9007199254740993123456789')
    expect(savedPayload().valuesJson).toContain('1.230000')
    expect(savedPayload().valuesJson).toContain('1E+1000')
  })

  it('supports progressive user typing for negative numbers, decimals, and exponents without bouncing back', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    const decInput = screen.getByRole('textbox', { name: 'decimal' })
    const saveBtn = screen.getByRole('button', { name: '保存配置' })

    // 清空并逐键输入负小数 "-0.54321"
    await user.clear(decInput)
    // 键入 "-"：中间态，展示格式错误，保存按钮应禁用
    await user.type(decInput, '-')
    expect(decInput).toHaveValue('-')
    expect(saveBtn).toBeDisabled()
    expect(screen.getByText('无效的数字格式。')).toBeInTheDocument()

    // 继续键入 "0."：仍是中间态
    await user.type(decInput, '0.')
    expect(decInput).toHaveValue('-0.')
    expect(saveBtn).toBeDisabled()

    // 键入完整合法数字 "54321"
    await user.type(decInput, '54321')
    expect(decInput).toHaveValue('-0.54321')
    expect(screen.queryByText('无效的数字格式。')).not.toBeInTheDocument()
    expect(saveBtn).not.toBeDisabled()

    await user.click(saveBtn)
    await waitFor(() => {
      expectSaved({ valuesJson: expect.stringContaining('"decimal":-0.54321') })
    })

    // 全局 mutationCache 保持为空
    expect(queryClient.getMutationCache().getAll()).toHaveLength(0)
  })

  it('omits an optional integer after it is set and explicitly unset', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal({
      ...samplePlugin,
      configuration: { ...samplePlugin.configuration, valuesJson: '{}' },
    })
    const input = screen.getByRole('textbox', { name: 'bigInt' })
    const unset = { name: '未设置 bigInt' }
    expect(input).toHaveValue('')
    expect(screen.queryByRole('button', unset)).not.toBeInTheDocument()
    await user.type(input, '25')
    expect(input).toHaveValue('25')
    await user.click(screen.getByRole('button', unset))
    expect(input).toHaveValue('')
    expect(screen.queryByRole('button', unset)).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(request).toHaveBeenCalled())
    expect(JSON.parse(savedPayload().valuesJson)).not.toHaveProperty('bigInt')
  })

  it('strictly validates integer fields and rejects decimals', async () => {
    const user = userEvent.setup()
    renderModal()

    const bigIntInput = screen.getByRole('textbox', { name: 'bigInt' })
    const saveBtn = screen.getByRole('button', { name: '保存配置' })

    await user.clear(bigIntInput)
    await user.type(bigIntInput, '123.45') // 尝试输入小数到 integer 字段
    expect(bigIntInput).toHaveValue('123.45')
    expect(screen.getByText('无效的整数格式。')).toBeInTheDocument()
    expect(saveBtn).toBeDisabled()
    fireEvent.change(bigIntInput, { target: { value: '1e3' } })
    expect(bigIntInput).toHaveValue('1e3')
    expect(saveBtn).toBeDisabled()
  })

  it('does not invent the first enum option for an absent optional field', () => {
    renderModal({
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesJson: sampleValuesJson.replace('"mode":"FAST",', ''),
      },
    })
    expect(screen.getByRole('button', { name: 'mode' })).not.toHaveTextContent('FAST')
  })

  it('offers the explicit unset entry for an optional enum and omits the key on save', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    // 已选择的 optional enum 必须能显式省略，而不是只能改成另一个合法选项。
    const unset = screen.getByRole('button', { name: '未设置 mode' })
    await user.click(unset)
    expect(screen.getByRole('button', { name: 'mode' })).toHaveAttribute('data-value', '')
    // 省略后字段不存在，省略入口随之消失。
    expect(screen.queryByRole('button', { name: '未设置 mode' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '保存配置' }))
    const values = JSON.parse(savedPayload().valuesJson) as Record<string, unknown>
    expect(Object.hasOwn(values, 'mode')).toBe(false)
  })

  it('keeps a required enum without an unset entry', () => {
    renderModal({
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesSchema: { ...sampleSchema, required: ['enabled', 'mode'] },
      },
    })
    expect(screen.getByRole('button', { name: 'mode' })).toHaveTextContent('FAST')
    expect(screen.queryByRole('button', { name: '未设置 mode' })).not.toBeInTheDocument()
    // 必填的其它标量同样不提供省略入口。
    expect(screen.queryByRole('button', { name: '未设置 enabled' })).not.toBeInTheDocument()
  })

  it('edits complex array container with raw JSON preserving big numbers', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal({
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesJson: sampleValuesJson.replace('["a","b"]', '[10,20]'),
        valuesSchema: {
          type: 'object',
          properties: { tags: { type: 'array', items: { type: 'number' } } },
          required: [],
          additionalProperties: true,
        },
      },
    })

    const tagsInput = screen.getByRole('textbox', { name: 'tags' })
    await user.clear(tagsInput)
    // 写入包含整数与小数的数组（[ 在 userEvent.type 中需转义为 [[）
    await user.type(tagsInput, '[[10,20.5]')

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    await waitFor(() => {
      expectSaved({ valuesJson: expect.stringContaining('[10,20.5]') })
    })
  })

  it('hides SET and CLEAR operations for INTERACTIVE plugin secrets', () => {
    const deepLinkPlugin: PluginDTO = {
      ...samplePlugin,
      authKind: { type: 'INTERACTIVE', automaticCallback: false, regionCandidates: ['CN'] },
    }
    renderModal(deepLinkPlugin)

    const secretItem = screen.getByTestId('secret-item-apiKey')
    expect(within(secretItem).queryByRole('button', { name: /Operation for apiKey/i })).not.toBeInTheDocument()
    expect(
      within(secretItem).getByText('此插件通过官方登录授权管理凭据。'),
    ).toBeInTheDocument()
  })

  it('retains SET secret without trimming or padding and verifies non-empty', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    const secretItem = screen.getByTestId('secret-item-apiKey')
    const opSelect = within(secretItem).getByRole('button', { name: /Operation for apiKey/i })
    await user.click(opSelect)
    await user.click(screen.getByRole('option', { name: '设置新值' }))

    const passwordInput = within(secretItem).getByLabelText('New secret for apiKey')
    // 输入带空格的密码，验证绝不被 trim
    await user.type(passwordInput, '  secret-with-spaces  ')

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    await waitFor(() => {
      expectSaved({
        secretPatch: {
          apiKey: { operation: 'SET', value: '  secret-with-spaces  ' },
        },
      })
    })
  })

  it('strictly validates CLEAR confirmation on submit', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    const secretItem = screen.getByTestId('secret-item-apiKey')
    const opSelect = within(secretItem).getByRole('button', { name: /Operation for apiKey/i })
    await user.click(opSelect)
    await user.click(screen.getByRole('option', { name: '清除' }))

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    expect(saveBtn).toBeDisabled()

    const confirmBox = within(secretItem).getByRole('checkbox', {
      name: /确认保存时清除此秘密凭据/i,
    })
    await user.click(confirmBox)
    expect(saveBtn).not.toBeDisabled()

    await user.click(saveBtn)
    await waitFor(() => {
      expectSaved({
        secretPatch: {
          apiKey: { operation: 'CLEAR' },
        },
      })
    })
  })

  it('handles 409 Conflict: retains user draft, displays conflict warning, and forbids auto retry', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockRejectedValue(
      new ApiError('Conflict', 409, 'version_conflict'),
    )
    renderModal()

    const enabledSwitch = screen.getByRole('switch', { name: 'enabled' })
    await user.click(enabledSwitch)

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    expect(await screen.findByTestId('plugin-config-conflict-banner')).toBeInTheDocument()
    expect(
      screen.getByText('配置已被其他操作修改，发生版本冲突。请刷新并查看最新改动。'),
    ).toBeInTheDocument()

    expect(enabledSwitch).not.toBeChecked()
    expect(request).toHaveBeenCalledTimes(1)
  })

  it('shows a blocking error for invalid saved values', () => {
    renderModal({
      ...samplePlugin,
      configuration: { ...samplePlugin.configuration, valuesJson: '{"bad":' },
    })

    expect(screen.getByRole('alert')).toHaveTextContent('已保存的配置无效')
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()
  })

  it('modifies string input and enum select in form mode', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()

    // 1. 修改 string 输入框
    const siteInput = screen.getByRole('textbox', { name: 'siteName' })
    await user.clear(siteInput)
    await user.type(siteInput, 'AwesomeSite')

    // 2. 修改 enum 下拉框
    const modeSelect = screen.getByRole('button', { name: 'mode' })
    await user.click(modeSelect)
    await user.click(screen.getByRole('option', { name: 'THOROUGH' }))

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    await waitFor(() => {
      expectSaved({ valuesJson: expect.stringContaining('"siteName":"AwesomeSite"') })
    })
  })

  it('edits dynamic object container with raw snippet and catches syntax errors', async () => {
    const user = userEvent.setup()
    const pluginWithOpenObject: PluginDTO = {
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesSchema: {
          type: 'object',
          properties: {
            customObj: {
              type: 'object',
              properties: {},
              required: [],
              additionalProperties: true,
              description: 'Open object',
            },
          },
          required: [],
          additionalProperties: false,
        },
        valuesJson: '{"customObj":{"big":9007199254740993123456789}}',
      },
    }
    renderModal(pluginWithOpenObject)

    const objArea = screen.getByRole('textbox', { name: 'customObj' })
    expect((objArea as HTMLTextAreaElement).value.replace(/\s+/g, '')).toBe(
      '{"big":9007199254740993123456789}',
    )

    // 输入非法 JSON
    await user.clear(objArea)
    await user.type(objArea, 'invalid')
    expect(screen.getByRole('alert')).toHaveTextContent(/无效的 JSON 容器格式/i)
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()

    // 输入合法 JSON
    await user.clear(objArea)
    await user.type(objArea, '{{"newVal":1e1000}')
    expect(screen.queryByText(/无效的 JSON 容器格式/i)).not.toBeInTheDocument()
  })

  it('shows a blocking error when the schema has unsupported keywords', () => {
    const pluginWithUnsupportedSchema: PluginDTO = {
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesSchema: {
          type: 'object',
          $ref: '#/unsupported/ref',
          properties: {},
        },
      },
    }

    renderModal(pluginWithUnsupportedSchema)
    expect(screen.getByRole('alert')).toHaveTextContent(
      '无法编辑此配置结构：Unsupported schema keyword "$ref"',
    )
    expect(screen.queryByRole('textbox', { name: 'JSON 编辑' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()
  })

  it('requires non-empty value when setting secret', async () => {
    const user = userEvent.setup()
    renderModal()

    const secretItem = screen.getByTestId('secret-item-apiKey')
    const opSelect = within(secretItem).getByRole('button', { name: /Operation for apiKey/i })
    await user.click(opSelect)
    await user.click(screen.getByRole('option', { name: '设置新值' }))

    const passwordInput = within(secretItem).getByLabelText('New secret for apiKey')
    // 输入字符然后清空成空字符串
    await user.type(passwordInput, 'a')
    await user.clear(passwordInput)

    // 点击保存
    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    expect(screen.getByRole('alert')).toHaveTextContent('秘密凭据 “apiKey” 需要非空值。')
    expect(request).not.toHaveBeenCalled()
  })

  it('handles general API errors and closes via cancel button', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockRejectedValue(new Error('Network error'))
    renderModal()

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    expect(await screen.findByRole('alert')).toHaveTextContent('Network error')

    // 点击取消关闭
    const cancelBtn = screen.getByRole('button', { name: '取消' })
    await user.click(cancelBtn)
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('shows an omitted optional switch at its default and saves an explicit change', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal({
      ...samplePlugin,
      configuration: { ...samplePlugin.configuration, valuesJson: '{}' },
    })

    const enabledSwitch = screen.getByRole('switch', { name: 'enabled' })
    expect(enabledSwitch).toBeChecked()
    expect(screen.queryByRole('button', { name: '未设置 enabled' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'JSON 编辑' })).not.toBeInTheDocument()
    await user.click(enabledSwitch)
    await user.click(screen.getByRole('button', { name: '保存配置' }))

    expect(JSON.parse(savedPayload().valuesJson)).toEqual({ enabled: false })
    expect(onSuccess).toHaveBeenCalledTimes(1)
  })

  it('does not restore unsubmitted secret text on remount', async () => {
    const user = userEvent.setup()
    async function selectSet() {
      await user.click(screen.getByRole('button', { name: 'Operation for apiKey' }))
      await user.click(screen.getByRole('option', { name: '设置新值' }))
      return screen.getByLabelText('New secret for apiKey')
    }
    const { unmount } = renderModal()
    const input = await selectSet()
    await user.type(input, 'local-draft')
    expect(input).toHaveValue('local-draft')
    unmount()
    renderModal()
    expect(await selectSet()).toHaveValue('')
    expect(request).not.toHaveBeenCalled()
    expect(queryClient.getMutationCache().getAll()).toHaveLength(0)
  })

  it('rejects wrong array roots and neighboring-field injection without updating the stored JSON', () => {
    renderModal()
    const tags = screen.getByRole('textbox', { name: 'tags' })
    for (const value of ['123', '{}', '[] ,"injected":1']) {
      fireEvent.change(tags, { target: { value } })
      expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()
      expect(screen.getByRole('alert')).toHaveTextContent('无效的 JSON 容器格式')
    }
    expect(request).not.toHaveBeenCalled()
  })

  it('blocks saving an invalid draft until the user resolves it', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    renderModal()
    fireEvent.change(screen.getByRole('textbox', { name: 'decimal' }), { target: { value: '-' } })
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()

    expect(request).not.toHaveBeenCalled()

    // 再次提交时发送用户刚输入的值。
    fireEvent.change(screen.getByRole('textbox', { name: 'decimal' }), {
      target: { value: '-2.500000' },
    })
    expect(screen.getByRole('button', { name: '保存配置' })).not.toBeDisabled()
    expect(screen.getByRole('textbox', { name: 'decimal' })).toHaveValue('-2.500000')
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expectSaved({ valuesJson: expect.stringContaining('"decimal":-2.500000') })
  })

  it('enforces minLength and maxItems from valuesSchema with localized messages before submitting', async () => {
    const user = userEvent.setup()
    vi.mocked(request).mockResolvedValue(samplePlugin)
    const constrainedPlugin: PluginDTO = {
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesJson: '{"siteName":"abcd","tags":["ok"]}',
        valuesSchema: {
          type: 'object',
          properties: {
            siteName: { type: 'string', minLength: 4 },
            tags: { type: 'array', maxItems: 2, items: { type: 'string', minLength: 2 } },
          },
          required: [],
          additionalProperties: false,
        },
      },
    }
    const { unmount } = renderModal(constrainedPlugin)

    const siteName = await screen.findByRole('textbox', { name: 'siteName' })
    await user.clear(siteName)
    await user.type(siteName, 'abc')
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expect(screen.getByRole('alert')).toHaveTextContent('$.siteName 至少需要 4 个字符')
    expect(request).not.toHaveBeenCalled()

    await user.clear(siteName)
    await user.type(siteName, 'abcde')
    const tags = screen.getByRole('textbox', { name: 'tags' })
    fireEvent.change(tags, { target: { value: '["ok","go","no"]' } })
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expect(screen.getByRole('alert')).toHaveTextContent('$.tags 最多包含 2 项')
    expect(request).not.toHaveBeenCalled()

    fireEvent.change(tags, { target: { value: '["ok","x"]' } })
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expect(screen.getByRole('alert')).toHaveTextContent('$.tags[1] 至少需要 2 个字符')
    expect(request).not.toHaveBeenCalled()

    fireEvent.change(tags, { target: { value: '["ok","go"]' } })
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(request).toHaveBeenCalledTimes(1))
    expectSaved({ valuesJson: '{"siteName":"abcde","tags":["ok","go"]}' })
    unmount()

    setLocale('en-US')
    renderModal(constrainedPlugin)
    const enSiteName = await screen.findByRole('textbox', { name: 'siteName' })
    await user.clear(enSiteName)
    await user.type(enSiteName, 'abc')
    await user.click(screen.getByRole('button', { name: 'Save Configuration' }))
    expect(screen.getByRole('alert')).toHaveTextContent('$.siteName must contain at least 4 characters')

    await user.clear(enSiteName)
    await user.type(enSiteName, 'abcde')
    fireEvent.change(screen.getByRole('textbox', { name: 'tags' }), {
      target: { value: '["ok","go","no"]' },
    })
    await user.click(screen.getByRole('button', { name: 'Save Configuration' }))
    expect(screen.getByRole('alert')).toHaveTextContent('$.tags must contain at most 2 items')
  })

  it('separates dotted property paths from nested paths and treats constructor as an own field', () => {
    renderModal({
      ...samplePlugin,
      configuration: {
        ...samplePlugin.configuration,
        valuesJson: '{"a.b":10,"a":{"b":20},"constructor":30}',
        valuesSchema: {
          type: 'object',
          properties: {
            'a.b': { type: 'integer' },
            a: {
              type: 'object',
              properties: { b: { type: 'integer' } },
              required: [],
              additionalProperties: false,
            },
            constructor: { type: 'integer' },
          },
          required: [],
          additionalProperties: false,
        },
      },
    })
    const dotted = screen.getByRole('textbox', { name: 'a.b' })
    const nested = screen.getByRole('textbox', { name: /^b$/ })
    expect(screen.getByRole('textbox', { name: 'constructor' })).toHaveValue('30')
    fireEvent.change(dotted, { target: { value: '-' } })
    fireEvent.change(nested, { target: { value: '-2' } })
    expect(dotted).toHaveValue('-')
    expect(nested).toHaveValue('-2')
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()
    fireEvent.change(dotted, { target: { value: '-1' } })
    expect(screen.getByRole('button', { name: '保存配置' })).not.toBeDisabled()
  })

  it('does not inherit secret values or CLEAR confirmation for a constructor secret', async () => {
    const user = userEvent.setup()
    renderModal({
      ...samplePlugin,
      authKind: { type: 'STATIC_KEY', secretField: 'constructor' },
      configuration: {
        ...samplePlugin.configuration,
        secrets: Object.fromEntries([['constructor', { description: 'Own secret', configured: true }]]),
      },
    })
    const item = screen.getByTestId('secret-item-constructor')
    await user.click(within(item).getByRole('button', { name: 'Operation for constructor' }))
    await user.click(screen.getByRole('option', { name: '清除' }))
    expect(within(item).getByRole('checkbox')).not.toBeChecked()
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled()
    await user.click(within(item).getByRole('button', { name: 'Operation for constructor' }))
    await user.click(screen.getByRole('option', { name: '设置新值' }))
    expect(within(item).getByLabelText('New secret for constructor')).toHaveValue('')
  })

  it('clears SET text before pending or failed requests and cannot revive it by changing operations', async () => {
    const user = userEvent.setup()
    let rejectRequest: (error: Error) => void = () => { throw new Error('request not pending') }
    vi.mocked(request).mockReturnValue(
      new Promise<PluginDTO>((_, reject) => { rejectRequest = reject }),
    )
    renderModal()
    const item = screen.getByTestId('secret-item-apiKey')
    const operation = within(item).getByRole('button', { name: 'Operation for apiKey' })
    await user.click(operation)
    await user.click(screen.getByRole('option', { name: '设置新值' }))
    const input = within(item).getByLabelText('New secret for apiKey')
    await user.type(input, 'temporary-local-secret')
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    expect(input).toHaveValue('')
    expect(queryClient.getMutationCache().getAll()).toHaveLength(0)
    rejectRequest(new ApiError('Conflict', 409, 'version_conflict'))
    expect(await screen.findByTestId('plugin-config-conflict-banner')).toBeInTheDocument()
    expect(input).toHaveValue('')
    expect(request).toHaveBeenCalledTimes(1)
    await user.type(input, 'second-local-secret')
    await user.click(operation)
    await user.click(screen.getByRole('option', { name: '保持不变' }))
    await user.click(operation)
    await user.click(screen.getByRole('option', { name: '设置新值' }))
    expect(within(item).getByLabelText('New secret for apiKey')).toHaveValue('')
  })
})
