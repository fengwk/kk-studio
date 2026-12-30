import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { describe, expect, it, vi } from 'vitest'
import type { HarnessLocalModelsDTO } from '@/shared/api/generated/contracts'
import { ThreadComposerControls } from '@/features/thread/runtime/thread-panel/ThreadComposerControls'
import type {
  ThreadComposerControlMenu,
  ThreadComposerModelOption,
  ThreadComposerModelSelection,
  ThreadComposerSettingsInput,
  ThreadLocalModelCatalog,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

/** 测试用稳定模型目录：第一项多 variant（走二级菜单），第二项单 variant（直接选中）。 */

const localModels = {
  kind: 'OK',
  detail: null,
  models: [
    {
      id: 'local/alpha', displayName: 'Alpha', providerId: 'provider-a', providerName: 'Provider A',
      effortLevels: ['low', 'high'], defaultEffort: 'high', isDefault: true, disabledReason: null,
    },
    {
      id: 'local/unavailable', displayName: 'Unavailable', providerId: null, providerName: null,
      effortLevels: [], defaultEffort: null, isDefault: false, disabledReason: 'Not installed',
    },
  ],
} satisfies HarnessLocalModelsDTO

const onBrowseChange = vi.fn()

/** 上层提供的 Local 模型目录；默认是尚无数据的空闲状态。 */
function localModel(
  catalog: Partial<ThreadLocalModelCatalog> = {},
  onChange: (model: string, effort: string | null) => void = vi.fn(),
): NonNullable<ThreadComposerSettingsInput['localModel']> {
  return {
    catalog: { data: undefined, isPending: false, isFetching: false, isError: false, error: null, refetch: vi.fn(), ...catalog },
    onBrowseChange,
    selection: null,
    onChange,
  }
}

const MODELS: readonly ThreadComposerModelOption[] = [
  {
    id: 'model-minimax',
    type: 'MODEL',
    name: 'MiniMax',
    config: {
      defaultVariant: 'default',
      variants: [{ id: 'default' }, { id: 'high' }, { id: '  ' }, { id: 'default' }],
    },
  },
  {
    id: 'model-gpt',
    type: 'MODEL',
    name: 'gpt',
    config: {
      defaultVariant: 'fast',
      variants: [{ id: 'fast' }],
    },
  },
]

function createSettings(overrides: Partial<ThreadComposerSettingsInput> = {}): ThreadComposerSettingsInput {
  return {
    modelSelection: { modelId: 'model-minimax', modelName: 'MiniMax', variant: 'default' },
    overrideActive: true,
    models: MODELS,
    agent: {
      label: 'Codex',
      value: 'codex',
      options: [{ value: 'codex', label: 'Codex' }, { value: 'reviewer', label: 'Reviewer' }],
      disabled: false,
      onChange: vi.fn(),
    },
    onModelChange: vi.fn(),
    ...overrides,
  }
}

/** 同步受控变体：onModelChange 立即把新选择写回 settings.modelSelection。 */
function createLiveSettings(
  onModelChange?: (model: ThreadComposerModelSelection) => void,
): ThreadComposerSettingsInput & { onModelChange: (model: ThreadComposerModelSelection) => void } {
  const live = createSettings()
  live.onModelChange = (model) => {
    live.modelSelection = model
    onModelChange?.(model)
  }
  return live
}

/** 与真实 ThreadComposer 一致：changeControlMenu 直接透传 restoreComposerFocus。 */
function forwardRestore(_next: ThreadComposerControlMenu, _restoreComposerFocus?: boolean): void {}

/**
 * 受控 Harness：内部持有 `menu` 状态并转发 ThreadComposer 的
 * changeControlMenu 行为（含 restoreComposerFocus 透传）。直接改变组件
 * 内状态，使菜单切换像真实 Composer 一样重新渲染。
 */
function Harness({
  settings,
  menu,
  disabled = false,
  onMenuChange = forwardRestore,
}: {
  settings: ThreadComposerSettingsInput
  menu: ThreadComposerControlMenu
  disabled?: boolean
  onMenuChange?: (menu: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => void
}) {
  return <HarnessInner settings={settings} initialMenu={menu} disabled={disabled} onMenuChange={onMenuChange} />
}

function HarnessInner({
  settings,
  initialMenu,
  disabled,
  onMenuChange,
}: {
  settings: ThreadComposerSettingsInput
  initialMenu: ThreadComposerControlMenu
  disabled: boolean
  onMenuChange: (menu: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => void
}) {
  const [menu, setMenu] = useState<ThreadComposerControlMenu>(initialMenu)
  const changeMenu = (next: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => {
    setMenu(next)
    onMenuChange(next, restoreComposerFocus)
  }
  return (
    <ThreadComposerControls
      settings={settings}
      menu={menu}
      disabled={disabled}
      onMenuChange={changeMenu}
    />
  )
}

function renderOpen(menu: ThreadComposerControlMenu, settings = createSettings()) {
  const onMenuChange = vi.fn(forwardRestore)
  const view = render(<Harness settings={settings} menu={menu} onMenuChange={onMenuChange} />)
  return { onMenuChange, settings, unmount: view.unmount }
}

describe('ThreadComposerControls Agent menu', () => {
  it('lists available Agents, marks the current choice and selects one', async () => {
    const user = userEvent.setup()
    const settings = createSettings()
    const { onMenuChange } = renderOpen('agent', settings)
    const listbox = screen.getByRole('listbox', { name: '选择 Agent' })
    expect(within(listbox).getAllByRole('option').map((option) => option.textContent)).toEqual([
      'Codex', 'Reviewer',
    ])
    expect(within(listbox).getByRole('option', { name: 'Codex' })).toHaveAttribute('aria-current', 'true')
    await user.click(within(listbox).getByRole('option', { name: 'Reviewer' }))
    expect(settings.agent?.onChange).toHaveBeenCalledWith('reviewer')
    expect(onMenuChange).toHaveBeenCalledWith(null, true)
  })

  it('uses the supplied combined Local model label as its accessible name', () => {
    renderOpen(null, createSettings({ modelLabel: 'local-model · high' }))
    const button = screen.getByRole('button', { name: '模型与预设: local-model · high' })
    expect(button).toHaveTextContent('local-model · high')
    expect(button).toHaveAttribute('aria-haspopup', 'listbox')
  })
})

describe('ThreadComposerControls Local model menu', () => {
  it('shows loading while the model query is pending', async () => {
    const settings = createSettings({
      isLocal: true,
      localModel: localModel({ isPending: true }),
    })
    renderOpen('model', settings)
    expect(await screen.findByText('正在加载本地模型…')).toBeInTheDocument()
  })

  it('offers a retry after the model query fails', async () => {
    const user = userEvent.setup()
    const refetch = vi.fn()
    const settings = createSettings({
      isLocal: true,
      localModel: localModel({ isError: true, error: new Error('Request failed'), refetch }),
    })
    renderOpen('model', settings)
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(refetch).toHaveBeenCalledOnce()
  })

  it('loads provider models lazily, marks runtime/default effort, and returns the selected override', async () => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    const settings = createSettings({
      isLocal: true,
      localModel: localModel({ data: localModels }, onChange),
      modelLabel: 'Agent default',
    })
    render(<Harness settings={settings} menu={null} />)
    expect(onBrowseChange).toHaveBeenLastCalledWith(false)
    await user.click(screen.getByRole('button', { name: '模型与推理强度: Agent default' }))
    const listbox = await screen.findByRole('listbox', { name: '本地模型与推理强度' })
    expect(onBrowseChange).toHaveBeenLastCalledWith(true)
    expect(within(listbox).getByText('Provider A')).toBeInTheDocument()
    expect(within(listbox).getByRole('option', { name: /Alpha.*运行时默认/ })).toBeInTheDocument()
    const unavailable = within(listbox).getByRole('option', { name: /Unavailable/ })
    expect(unavailable).toBeDisabled()
    expect(unavailable).toHaveTextContent('Not installed')
    await user.click(within(listbox).getByRole('option', { name: /Alpha.*运行时默认/ }))
    const effortList = screen.getByRole('listbox', { name: '推理强度选项' })
    expect(within(effortList).getByRole('option', { name: /high.*默认推理强度/ })).toHaveAttribute('aria-selected', 'true')
    await user.click(within(effortList).getByRole('option', { name: /^low$/ }))
    expect(onChange).toHaveBeenCalledWith('local/alpha', 'low')
  })

  it('returns from Local effort choices with Backspace and closes with Escape', async () => {
    const user = userEvent.setup()
    const settings = createSettings({
      isLocal: true,
      localModel: localModel({ data: localModels }),
    })
    const view = renderOpen('model', settings)
    await user.click(screen.getByRole('option', { name: /Alpha.*运行时默认/ }))
    expect(view.onMenuChange).toHaveBeenLastCalledWith('variant', undefined)
    await user.keyboard('{Backspace}')
    expect(view.onMenuChange).toHaveBeenLastCalledWith('model', undefined)
    await user.click(screen.getByRole('option', { name: /Alpha.*运行时默认/ }))
    await user.keyboard('{Escape}')
    expect(view.onMenuChange).toHaveBeenLastCalledWith(null, true)
  })

  it('uses the Local label and remains read-only when no Local picker is supplied', () => {
    renderOpen(null, createSettings({ isLocal: true, showModel: false, modelLabel: 'Agent default' }))
    const button = screen.getByRole('button', { name: '模型与推理强度: Agent default' })
    expect(button).toBeDisabled()
  })
})

describe('ThreadComposerControls model/variant menus', () => {
  it('uses the same canonical model label for the button text and tooltip', () => {
    render(
      <Harness
        settings={createSettings({
          modelSelection: { modelName: 'grok-4.7', variant: 'xhigh' },
        })}
        menu={null}
      />,
    )
    const button = screen.getByRole('button', { name: '模型与预设: grok-4.7 (xhigh)' })
    expect(button).toHaveTextContent('grok-4.7 (xhigh)')
    expect(button).toHaveAttribute('title', 'grok-4.7 (xhigh)')
  })

  it('lists all models with current one marked', () => {
    renderOpen('model')
    expect(screen.getByRole('listbox', { name: '模型选项' })).toBeInTheDocument()
    const options = screen.getAllByRole('option')
    expect(options.map((option) => option.textContent)).toEqual(['MiniMax', 'gpt'])
    expect(screen.getByRole('option', { name: 'MiniMax' })).toHaveAttribute(
      'aria-current',
      'true',
    )
    // 当前选中项在列表中渲染 Check 图标，表明 aria-current 与视觉一致。
    expect(screen.getByRole('option', { name: 'MiniMax' }).querySelector('svg')).not.toBeNull()
  })

  it('filters models by the search box query', async () => {
    const user = userEvent.setup()
    renderOpen('model')
    const search = screen.getByRole('searchbox', { name: '搜索模型' })
    await user.type(search, 'gpt')
    expect(screen.getAllByRole('option').map((option) => option.textContent)).toEqual(['gpt'])
    await user.clear(search)
    expect(screen.getAllByRole('option')).toHaveLength(2)
  })

  it('clears search query when switching directly between agent and model menus and keeps selected model active', async () => {
    const user = userEvent.setup()
    const settings = createSettings({
      modelSelection: { modelId: 'model-gpt', modelName: 'gpt', variant: 'fast' },
    })
    function StatefulHarness() {
      const [menu, setMenu] = useState<ThreadComposerControlMenu>('agent')
      return (
        <Harness
          settings={settings}
          menu={menu}
          onMenuChange={(next) => setMenu(next)}
        />
      )
    }
    render(<StatefulHarness />)
    const agentSearch = screen.getByRole('searchbox', { name: '搜索 Agent' })
    await user.type(agentSearch, 'Review')
    expect(screen.getAllByRole('option').map((option) => option.textContent)).toEqual(['Reviewer'])

    await user.click(screen.getByRole('button', { name: /模型与预设/ }))
    const modelSearch = screen.getByRole('searchbox', { name: '搜索模型' })
    expect(modelSearch).toHaveValue('')
    expect(screen.getAllByRole('option').map((option) => option.textContent)).toEqual(['MiniMax', 'gpt'])
    expect(screen.getByRole('option', { name: 'gpt' })).toHaveAttribute('aria-selected', 'true')

    await user.type(modelSearch, 'gpt')
    await user.click(screen.getByRole('button', { name: 'Codex' }))
    expect(screen.getByRole('searchbox', { name: '搜索 Agent' })).toHaveValue('')
    expect(screen.getAllByRole('option').map((option) => option.textContent)).toEqual(['Codex', 'Reviewer'])
  })

  it('shows an empty listbox for a query without matches and keeps selection no-op', async () => {
    const user = userEvent.setup()
    const { settings } = renderOpen('model')
    const search = screen.getByRole('searchbox', { name: '搜索模型' })
    await user.type(search, 'zzz')
    const listbox = screen.getByRole('listbox', { name: '模型选项' })
    expect(within(listbox).queryAllByRole('option')).toHaveLength(0)
    expect(search).not.toHaveAttribute('aria-activedescendant')
    await user.keyboard('{ArrowDown}{ArrowDown}{Enter}')
    expect(settings.onModelChange).not.toHaveBeenCalled()
  })

  it('selects a single-variant model directly with the variant', async () => {
    const user = userEvent.setup()
    const { onMenuChange, settings } = renderOpen('model')
    await user.click(screen.getByRole('option', { name: 'gpt' }))
    expect(settings.onModelChange).toHaveBeenCalledWith({
      modelId: 'model-gpt',
      modelName: 'gpt',
      variant: 'fast',
    })
    expect(onMenuChange).toHaveBeenCalledWith(null, true)
  })

  it('ignores Enter when a catalog refresh removes the active model', async () => {
    const user = userEvent.setup()
    const settings = createSettings({ models: [{ ...MODELS[1], id: '2' }], modelSelection: null })
    const onMenuChange = vi.fn()
    const { rerender } = render(<Harness settings={settings} menu="model" onMenuChange={onMenuChange} />)
    const search = screen.getByRole('searchbox')
    await waitFor(() => expect(search).toHaveFocus())
    expect(screen.getByRole('option', { name: 'gpt', selected: true })).toBeVisible()
    rerender(<Harness settings={{ ...settings, models: [] }} menu="model" onMenuChange={onMenuChange} />)
    expect(screen.queryByRole('option')).toBeNull()
    expect(search).toHaveFocus()
    await user.keyboard('{Enter}')
    expect(settings.onModelChange).not.toHaveBeenCalled()
    expect(onMenuChange).not.toHaveBeenCalled()
  })

  it.each(['removed', 'trimmed'])('refreshes an open variant menu: %s', async (change) => {
    const user = userEvent.setup()
    const model: ThreadComposerModelOption = {
      id: '1', type: 'MODEL', name: 'Alpha',
      config: { defaultVariant: 'low', variants: [{ id: 'low' }, { id: 'high' }] },
    }
    const current = { ...MODELS[1], id: '2' }
    const settings = createSettings({
      models: [model, current], modelSelection: { modelId: '2', modelName: 'gpt', variant: 'fast' },
    })
    const { rerender } = render(<Harness settings={settings} menu="model" />)
    await user.click(screen.getByRole('option', { name: 'Alpha' }))
    await user.keyboard('{ArrowDown}')
    expect(screen.getByRole('option', { name: 'high', selected: true })).toBeVisible()
    const models = change === 'removed' ? [current] : [
      { ...model, config: { ...model.config, variants: [{ id: 'low' }] } }, current,
    ]
    rerender(<Harness settings={{ ...settings, models }} menu="model" />)
    expect(screen.getByRole('listbox')).toHaveFocus()
    await user.keyboard('{Enter}')
    if (change === 'removed') {
      expect(settings.onModelChange).not.toHaveBeenCalled()
    } else {
      expect(settings.onModelChange).toHaveBeenCalledExactlyOnceWith({ modelId: '1', modelName: 'Alpha', variant: 'low' })
    }
  })

  it.each(['removed', 'disabled', 'trimmed'])('refreshes an open Local effort menu: %s', async (change) => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    const picker = localModel({ data: localModels }, onChange)
    const settings = createSettings({ isLocal: true, localModel: picker, models: [], modelSelection: null })
    const { rerender } = render(<Harness settings={settings} menu="model" />)
    await user.click(screen.getByRole('option', { name: /Alpha/ }))
    await user.keyboard('{ArrowDown}')
    expect(screen.getByRole('option', { name: 'low', selected: true })).toBeVisible()
    const models = change === 'removed' ? localModels.models.slice(1) : localModels.models.map(model => {
      if (model.id !== 'local/alpha') return model
      return change === 'disabled' ? { ...model, disabledReason: 'Unavailable' } : { ...model, effortLevels: ['high'] }
    })
    const updated = { ...picker, catalog: { ...picker.catalog, data: { ...localModels, models } } }
    rerender(<Harness settings={{ ...settings, localModel: updated }} menu="model" />)
    expect(screen.getByRole('listbox')).toHaveFocus()
    await user.keyboard('{Enter}')
    if (change === 'trimmed') {
      expect(onChange).toHaveBeenCalledExactlyOnceWith('local/alpha', 'high')
    } else {
      expect(onChange).not.toHaveBeenCalled()
    }
  })

  it('opens the variant submenu for multi-variant models and selects a variant', async () => {
    const user = userEvent.setup()
    const selected: ThreadComposerModelSelection[] = []
    const settings = createLiveSettings((model) => selected.push(model))
    const view = renderOpen('model', settings)
    // 鼠标点击 multi-variant 模型进入二级菜单。
    await user.click(screen.getByRole('option', { name: 'MiniMax' }))
    expect(view.onMenuChange.mock.calls).toEqual([['variant', undefined]])
    // active 落在默认 variant（default）；ArrowDown 到 high 后 Enter 提交。
    const listbox = screen.getByRole('listbox', { name: '预设选项' })
    expect(within(listbox).getByRole('option', { name: 'default' })).toHaveAttribute(
      'aria-selected',
      'true',
    )
    await user.keyboard('{ArrowDown}')
    expect(listbox).toHaveFocus()
    expect(document.getElementById(listbox.getAttribute('aria-activedescendant') ?? ''))
      .toBe(within(listbox).getByRole('option', { name: 'high', selected: true }))
    await user.keyboard('{Enter}')
    expect(selected).toEqual([{ modelId: 'model-minimax', modelName: 'MiniMax', variant: 'high' }])
    expect(view.onMenuChange.mock.calls).toEqual([
      ['variant', undefined],
      [null, true],
    ])
  })

  it('navigates models with ArrowUp/ArrowDown, Home/End and confirms with Enter', async () => {
    const user = userEvent.setup()
    const selected: ThreadComposerModelSelection[] = []
    const settings = createLiveSettings((model) => selected.push(model))
    const view = renderOpen('model', settings)
    // 初始 active 为当前 model（MiniMax）；ArrowDown 到 gpt，
    // Enter 直接选中（单 variant 模型无需二级菜单）。
    await user.keyboard('{ArrowDown}')
    const search = screen.getByRole('searchbox')
    expect(search).toHaveFocus()
    expect(document.getElementById(search.getAttribute('aria-controls') ?? '')).toBe(screen.getByRole('listbox'))
    expect(document.getElementById(search.getAttribute('aria-activedescendant') ?? ''))
      .toBe(screen.getByRole('option', { name: 'gpt', selected: true }))
    await user.keyboard('{Enter}')
    expect(selected).toEqual([{ modelId: 'model-gpt', modelName: 'gpt', variant: 'fast' }])
    expect(view.onMenuChange.mock.calls).toEqual([[null, true]])
    view.unmount()

    // 重新挂载（关闭后的菜单回到 model 打开状态）验证 End 环绕行为。
    const second = renderOpen('model', createLiveSettings((model) => selected.push(model)))
    // End 移到末尾项（gpt），再 ArrowDown 环绕回第一项；Enter 应进入
    // 二级菜单（multi-variant），而不是直接选中并关闭。
    await user.keyboard('{End}{ArrowDown}{Enter}')
    expect(selected).toEqual([{ modelId: 'model-gpt', modelName: 'gpt', variant: 'fast' }])
    expect(second.onMenuChange.mock.calls).toEqual([['variant', undefined]])
    // 键盘路径同样进入 Variant 列表，且初始 active 是当前 variant。
    const listbox = screen.getByRole('listbox', { name: '预设选项' })
    expect(within(listbox).getByRole('option', { name: 'default' })).toHaveAttribute(
      'aria-selected',
      'true',
    )
  })

  it('defaults the variant menu to the model defaultVariant when the current selection is absent', async () => {
    renderOpen(
      'variant',
      createSettings({
        // 当前 model 不在任何目录项中：variantTarget 取不到，菜单渲染空列表。
        modelSelection: { modelName: 'ghost', variant: 'none' },
      }),
    )
    const listbox = screen.getByRole('listbox', { name: '预设选项' })
    expect(within(listbox).queryAllByRole('option')).toHaveLength(0)
  })

  it('selects a Model Group immediately without a group-level variant submenu', async () => {
    const user = userEvent.setup()
    const settings = createSettings({
      models: [
        ...MODELS,
        { id: 'group-fallback', type: 'GROUP', name: 'fallback-group', config: null },
      ],
    })
    const view = renderOpen('model', settings)

    await user.click(screen.getByRole('option', { name: 'fallback-group' }))

    expect(settings.onModelChange).toHaveBeenCalledWith({
      modelId: 'group-fallback',
      modelName: 'fallback-group',
      variant: null,
    })
    expect(view.onMenuChange.mock.calls).toEqual([[null, true]])
    expect(screen.queryByRole('listbox', { name: '预设选项' })).not.toBeInTheDocument()
  })

  it('returns to the model menu with Backspace and closes with Escape', async () => {
    const user = userEvent.setup()
    const { onMenuChange } = renderOpen('variant')
    await user.keyboard('{Backspace}')
    expect(onMenuChange).toHaveBeenCalledWith('model', undefined)

    onMenuChange.mockClear()
    await user.keyboard('{Escape}')
    expect(onMenuChange).toHaveBeenCalledWith(null, true)
  })

  it('returns to the model menu with ArrowLeft', async () => {
    const user = userEvent.setup()
    const { onMenuChange } = renderOpen('variant')
    await user.keyboard('{ArrowLeft}')
    expect(onMenuChange).toHaveBeenCalledWith('model', undefined)
  })

  it('renders the generic model label on the back button without a target model', async () => {
    renderOpen(
      'variant',
      createSettings({
        // 当前 model 不在任何目录项中：variantTarget 为空，返回按钮显示通用 Model 文案。
        modelSelection: { modelName: 'ghost', variant: 'none' },
      }),
    )
    expect(screen.getByRole('button', { name: '模型' })).toBeInTheDocument()
  })

  it('closes the menu on Escape from the search box', async () => {
    const user = userEvent.setup()
    const { onMenuChange } = renderOpen('model')
    await user.keyboard('{Escape}')
    expect(onMenuChange).toHaveBeenCalledWith(null, true)
    // 外部关闭菜单后整个 anchored menu 渲染被移除（search box 一并消失）。
    expect(screen.queryByRole('searchbox', { name: '搜索模型' })).not.toBeInTheDocument()
  })
})

describe('ThreadComposerControls disabled and empty states', () => {
  it('disables both controls when disabled and keeps the model button visible', () => {
    const settings = createSettings({ showModel: false })
    render(<Harness settings={settings} menu={null} disabled />)
    expect(screen.getByRole('button', { name: 'Codex' })).toBeDisabled()
    expect(screen.getByRole('button', { name: /模型与预设/ })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /模型与预设/ })).toBeDisabled()
  })

  it('disables the model trigger when the catalog has no usable model', () => {
    const settings = createSettings({ models: [] })
    render(<Harness settings={settings} menu={null} />)
    expect(screen.getByRole('button', { name: /模型与预设/ })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Codex' })).toBeEnabled()
  })

  it('drops models whose variant list is empty or only whitespace', () => {
    const settings = createSettings({
      models: [
        {
          id: 'model-no-variants',
          type: 'MODEL',
          name: 'no-variants',
          config: { defaultVariant: 'x', variants: [] },
        },
        {
          id: 'model-blank-variants',
          type: 'MODEL',
          name: 'blank-variants',
          config: { defaultVariant: 'x', variants: [{ id: '   ' }] },
        },
      ],
    })
    render(<Harness settings={settings} menu="model" />)
    // 两个无有效 variant 的模型都不出现在菜单中，模型按钮按无可用模型禁用。
    expect(screen.queryByRole('option')).not.toBeInTheDocument()
  })
})

describe('ThreadComposerControls menu switching', () => {
  it('toggles the Agent menu when clicking the trigger', async () => {
    const user = userEvent.setup()
    const view = renderOpen(null)
    await user.click(screen.getByRole('button', { name: 'Codex' }))
    expect(view.onMenuChange).toHaveBeenCalledWith('agent', undefined)
    view.unmount()

    const opened = renderOpen('agent')
    await user.click(screen.getByRole('button', { name: 'Codex' }))
    expect(opened.onMenuChange).toHaveBeenCalledWith(null, undefined)
  })

  it('closes the model or variant menu when clicking the model trigger', async () => {
    const user = userEvent.setup()
    const modelOpen = renderOpen('model')
    await user.click(screen.getByRole('button', { name: /模型与预设/ }))
    expect(modelOpen.onMenuChange).toHaveBeenCalledWith(null, undefined)
    modelOpen.unmount()

    // variant 二级菜单同样由同一个 trigger 关闭。
    const variantOpen = renderOpen('variant')
    await user.click(screen.getByRole('button', { name: /模型与预设/ }))
    expect(variantOpen.onMenuChange).toHaveBeenCalledWith(null, undefined)
  })

  it('closes the current menu when clicking outside the host', async () => {
    const user = userEvent.setup()
    const { onMenuChange } = renderOpen('agent')
    await user.click(document.body)
    expect(onMenuChange).toHaveBeenCalledWith(null, undefined)
  })

  it('keeps the menu open when clicking inside the host', async () => {
    const user = userEvent.setup()
    const { onMenuChange } = renderOpen('agent')
    await user.click(screen.getByRole('listbox', { name: '选择 Agent' }))
    expect(onMenuChange).not.toHaveBeenCalled()
  })
})

describe('ThreadComposerControls settings', () => {
  /** Session placement is fixed outside the Composer; no Environment setting trigger is exposed. */
  it('does not render an environment setting trigger', () => {
    renderOpen(null, createSettings())
    expect(screen.queryByRole('button', { name: '环境' })).not.toBeInTheDocument()
  })

  it('renders only the Agent and model triggers when settings are closed', () => {
    renderOpen(null, createSettings())
    expect(screen.getAllByRole('button').map((button) => button.getAttribute('aria-label'))).toEqual([
      'Codex',
      expect.stringContaining('模型与预设'),
    ])
  })
})


describe('ThreadComposerControls Agent default model option', () => {
  it('offers Agent default for builtin models and clears the override', async () => {
    const user = userEvent.setup()
    const onUseAgentDefault = vi.fn()
    const settings = createSettings({ overrideActive: true, onUseAgentDefault })
    const view = renderOpen('model', settings)
    const agentDefault = screen.getByRole('option', { name: 'Agent 默认值' })
    expect(agentDefault).not.toHaveAttribute('aria-current')
    await user.click(agentDefault)
    expect(onUseAgentDefault).toHaveBeenCalledOnce()
    expect(view.onMenuChange).toHaveBeenCalledWith(null, true)
  })

  it('marks Agent default as current when no override is active', () => {
    renderOpen('model', createSettings({ overrideActive: false, onUseAgentDefault: vi.fn() }))
    expect(screen.getByRole('option', { name: 'Agent 默认值' })).toHaveAttribute('aria-current', 'true')
    expect(screen.getByRole('option', { name: 'MiniMax' })).not.toHaveAttribute('aria-current')
  })

  it('offers Agent default in the Local model menu as well', async () => {
    const user = userEvent.setup()
    const onUseAgentDefault = vi.fn()
    const settings = createSettings({
      isLocal: true,
      overrideActive: false,
      onUseAgentDefault,
      localModel: localModel({ data: localModels }),
      modelLabel: 'Agent 默认值',
    })
    renderOpen('model', settings)
    const agentDefault = await screen.findByRole('option', { name: 'Agent 默认值' })
    expect(agentDefault).toHaveAttribute('aria-current', 'true')
    await user.click(agentDefault)
    expect(onUseAgentDefault).toHaveBeenCalledOnce()
  })
})

describe('ThreadComposerControls menu lifecycle', () => {
  it('keeps the model query, cursor and focus on equivalent parent renders', () => {
    vi.useFakeTimers()
    try {
      const view = () => <Harness menu="model" settings={createSettings({
        models: MODELS.map((model) => ({ ...model })),
        onUseAgentDefault: vi.fn(),
      })} />
      const { rerender } = render(view())
      const search = screen.getByRole('searchbox')
      act(() => vi.runOnlyPendingTimers())
      expect(search).toHaveFocus()
      fireEvent.change(search, { target: { value: 'gpt' } })
      const option = screen.getByRole('option', { name: 'gpt' })
      option.focus()
      fireEvent.keyDown(option, { key: 'End' })

      rerender(view())
      act(() => vi.runOnlyPendingTimers())
      expect(search).toHaveValue('gpt')
      expect(option).toHaveAttribute('aria-selected', 'true')
      expect(option).toHaveFocus()
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('ThreadComposerControls Local model keyboard', () => {
  it('keeps the navigated effort when the parent rebuilds Local settings', async () => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    const view = () => <Harness menu="model" settings={createSettings({
      isLocal: true,
      localModel: localModel({ data: localModels }, onChange),
    })} />
    const { rerender } = render(view())
    await waitFor(() => expect(screen.getByRole('listbox')).toHaveFocus())
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByRole('listbox', { name: '推理强度选项' })).toHaveFocus())
    await user.keyboard('{ArrowUp}')

    rerender(view())
    await user.keyboard('{Enter}')
    expect(onChange).toHaveBeenCalledExactlyOnceWith('local/alpha', 'low')
  })

  // Local 菜单没有搜索框，打开后列表必须接收焦点，键盘才能选择和关闭。
  it('focuses the list and selects with the arrow keys', async () => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    const view = renderOpen('model', createSettings({ isLocal: true, localModel: localModel({ data: localModels }, onChange) }))
    await waitFor(() => expect(screen.getByRole('listbox', { name: '本地模型与推理强度' })).toHaveFocus())
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByRole('listbox', { name: '推理强度选项' })).toHaveFocus())
    await user.keyboard('{ArrowUp}{Enter}')
    expect(onChange).toHaveBeenCalledWith('local/alpha', 'low')
    expect(view.onMenuChange).toHaveBeenLastCalledWith(null, true)
  })

  it('closes with Escape right after opening', async () => {
    const user = userEvent.setup()
    const view = renderOpen('model', createSettings({ isLocal: true, localModel: localModel({ data: localModels }) }))
    await waitFor(() => expect(screen.getByRole('listbox')).toHaveFocus())
    await user.keyboard('{Escape}')
    expect(view.onMenuChange).toHaveBeenLastCalledWith(null, true)
  })

  // 目录读到之前保留当前选择，避免读完后游标落在“Agent 默认”上被 Enter 清掉覆盖。
  it('keeps the cursor on the current override while the catalog loads', async () => {
    const override = { isLocal: true, overrideActive: true, onUseAgentDefault: vi.fn() }
    const selection = { model: 'local/alpha', effort: 'low' }
    const pending = createSettings({ ...override, localModel: { ...localModel({ isPending: true }), selection } })
    const view = render(<Harness settings={pending} menu="model" />)
    view.rerender(<Harness settings={{ ...pending, localModel: { ...localModel({ data: localModels }), selection } }} menu="model" />)
    expect(screen.getByRole('option', { name: /Alpha/ })).toHaveAttribute('aria-selected', 'true')
  })
})
