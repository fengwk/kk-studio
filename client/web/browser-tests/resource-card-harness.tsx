import { createRoot } from 'react-dom/client'
import { useState } from 'react'
import { Bot, Box, Download, Pencil, SlidersHorizontal, Trash2 } from 'lucide-react'
import '@/styles.css'
import { ResourceCard } from '@/shared/ui/cards/ResourceCard'
import { ResourcePageLayout } from '@/shared/ui/cards/ResourcePageLayout'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { Badge } from '@/shared/ui/data/Badge'
import { Button } from '@/shared/ui/controls/Button'
import { CreateCard } from '@/shared/ui/feedback/CreateCard'
import { AgentForm } from '@/features/catalog/AiAgentResourceForm'
import { ModelForm } from '@/features/catalog/AiModelResourceForm'
import { ProviderForm } from '@/features/catalog/AiProviderResourceForm'
import { emptyAgentDraft, emptyModelDraft, emptyProviderDraft } from '@/features/catalog/ai-resource-draft-codecs'
import { AgentsPanel, ModelsPanel, ProvidersPanel } from '@/features/catalog/AiConsolePanels'
import { ProviderResourceCard } from '@/features/catalog/AiProviderResourceCard'
import { setLocale } from '@/shared/i18n'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { PluginsTab } from '@/features/extensions/PluginsTab'
import type { AgentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

const EN = new URLSearchParams(location.search).get('locale') === 'en-US'
setLocale(EN ? 'en-US' : 'zh-CN')

/** 元信息标签夹具：英文多词标签用于验证标签列不按字符断词。 */
const LABEL_ROWS: Array<[string, string]> = EN
  ? [
      ['Default Environment', 'local-node-primary'],
      ['Last Updated', '2026-10-01T00:00:00Z'],
      ['Model Timeout', '1800s'],
      ['Context Window', '200000'],
    ]
  : [
      ['默认环境', 'local-node-primary'],
      ['最后更新', '2026-10-01T00:00:00Z'],
      ['模型超时', '1800s'],
      ['上下文窗口', '200000'],
    ]

const LONG_TITLE =
  'a-very-long-resource-name-that-must-be-truncated-with-the-full-name-kept-available'

const LONG_VALUE =
  '这是一段很长的说明文字，用于验证资源卡在窄容器内自然换行，而不是横向溢出或挤掉底部动作区。'

/**
 * 在真实浏览器中验证共享资源卡的实际几何与颜色：
 * 16px 内边距、12px 圆角、40px 图标框、15px/600 标题、13px 正文、12px 辅助信息、
 * 28px 紧凑动作、无固定 min-height、窄屏单列且无横向溢出、长标题省略但保留完整名称。
 */
export function ResourceCardHarnessApp() {
  return (
    <div className="harness-root" style={{ padding: 24 }}>
      <ResourceGrid>
        <CreateCard title="新建资源" subtitle="创建一个新的资源" onClick={() => undefined} />
        <ResourceCard
          className="harness-standard"
          icon={<Bot />}
          title="标准资源卡"
          subtitle="标准副标题"
          badge={
            <span id="standard-badge" className="ui-badge is-success">
              Ready
            </span>
          }
          meta={[
            ['类型', 'agent'],
            { label: '工具', tags: ['read', 'shell', 'grep', 'write'], limit: 2 },
            ['超时', '180s'],
            ['空闲', '1500ms'],
          ]}
          actions={
            <>
              <Button size="compact">
                <Pencil aria-hidden="true" />
                编辑
              </Button>
              <Button id="card-disabled-action" variant="secondary" size="compact" danger disabled>
                <Trash2 aria-hidden="true" />
                删除
              </Button>
            </>
          }
        />
        <ResourceCard
          className="harness-second"
          icon={<Bot />}
          title="第二张资源卡"
          subtitle="同一栅格的相邻卡片"
          meta={[['类型', 'model']]}
        />
      </ResourceGrid>

      {/* 非栅格容器：单独测量“没有默认固定 min-height”和窄容器下的长内容表现。 */}
      <div className="harness-solo" style={{ marginTop: 24 }}>
        <ResourceCard
          className="harness-minimal"
          icon={<Bot />}
          title="最小内容"
          meta={[['类型', 'agent']]}
        />
        <ResourceCard
          className="harness-labels"
          icon={<Bot />}
          title={EN ? 'Meta label column' : '元信息标签列'}
          meta={LABEL_ROWS}
        />
        <ResourceCard
          className="harness-long"
          icon={<Bot />}
          title={LONG_TITLE}
          subtitle={LONG_VALUE}
          meta={[
            { label: '详情', value: LONG_VALUE, wrap: true },
            ['空值', ''],
          ]}
          actions={
            <Button id="card-focus-target" size="compact">
              主要动作
            </Button>
          }
        />
      </div>
    </div>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  const params = new URLSearchParams(location.search)
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  createRoot(rootEl).render(
    <QueryClientProvider client={queryClient}>
      {params.has('plugins') ? (
        <main style={{ padding: 16 }}>
          <PluginsTab />
        </main>
      ) : params.has('forms') ? (
        <ResourceFormsHarness />
      ) : params.has('panels') ? (
        <PanelsHarness />
      ) : params.has('provider') ? (
        <ProviderCardHarness />
      ) : (
        <ResourceCardHarnessApp />
      )}
    </QueryClientProvider>,
  )
}

const SAMPLE_MODEL: ModelDTO = {
  id: '00000000-0000-4000-8000-000000002001',
  providerName: 'openai',
  type: 'MODEL',
  name: 'gpt-4o',
  modelId: 'gpt-4o',
  description: 'OpenAI 旗舰多模态思考与生成模型',
  config: {
    limit: { context: 128000, output: 4096 },
    abilities: {
      tools: true,
      reasoning: true,
      midConversationSystemMessages: false,
      messageLevelEffort: false,
      inputModalities: ['TEXT', 'IMAGE'],
    },
    pricing: {
      base: { input: '2.5', output: '10', cacheRead: '1.25', cacheWrite: '2.5', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
    defaultVariant: 'standard',
    variants: [
      { id: 'standard', reasoningEffort: 'HIGH', promptCacheRetention: 'SHORT' },
      { id: 'fast', reasoningEffort: 'low', promptCacheRetention: 'SHORT' },
    ],
  },
  version: '1',
  createdAt: 0,
  updatedAt: 0,
}

const LONG_MODEL: ModelDTO = {
  ...SAMPLE_MODEL,
  id: '00000000-0000-4000-8000-000000002002',
  type: 'MODEL',
  name: 'gpt-4o-extended',
  modelId: 'gpt-4o-extended-wire-long-identifier',
  description:
    '这是一段较长的模型描述文本，用于验证卡片在拥有更多业务元数据、多个变体标签以及长说明时能够按内容自然撑开高度，而不会受到固定高度限制。',
  config: {
    ...SAMPLE_MODEL.config!,
    variants: [
      { id: 'variant-alpha-primary', reasoningEffort: 'HIGH', promptCacheRetention: 'SHORT' },
      { id: 'variant-beta-secondary', reasoningEffort: 'medium', promptCacheRetention: 'SHORT' },
      { id: 'variant-gamma-experimental', reasoningEffort: 'low', promptCacheRetention: 'SHORT' },
    ],
  },
}

const SAMPLE_PROVIDER: ProviderDTO = {
  id: '00000000-0000-4000-8000-000000002004',
  name: 'openai',
  description: 'OpenAI 官方 API 服务提供方',
  providerType: 'openai',
  promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
  baseUrl: 'https://api.openai.com/v1',
  credential: { configured: true },
  modelCallTimeoutMillis: '60000',
  modelCallIdleTimeoutMillis: '15000',
  modelHttpRetryStatusCodes: [429, 500, 502, 503],
  version: '1',
  createdAt: 1790812800,
  updatedAt: 1790812800,
}

const ALT_PROVIDER: ProviderDTO = {
  ...SAMPLE_PROVIDER,
  id: '00000000-0000-4000-8000-000000002005',
  name: 'anthropic',
  description: 'Anthropic API',
  providerType: 'anthropic',
  baseUrl: 'https://api.anthropic.com',
  credential: { configured: false },
  modelHttpRetryStatusCodes: null,
}

const THIRD_PROVIDER: ProviderDTO = {
  ...SAMPLE_PROVIDER,
  id: '00000000-0000-4000-8000-000000002006',
  name: 'deepseek',
  description: 'DeepSeek 长链路模型服务商，支持高并发推理与多状态码自动重试配置说明',
  providerType: 'openai',
  baseUrl: 'https://api.deepseek.com/v1',
  modelHttpRetryStatusCodes: [429, 500, 502, 503, 504],
}

const GROUP_MODEL: ModelDTO = {
  id: '00000000-0000-4000-8000-000000002003',
  type: 'GROUP',
  name: 'routing-group',
  description: '主备路由组',
  group: {
    members: [
      { modelName: 'gpt-4o', variant: 'standard' },
      { modelName: 'gpt-4o-extended', variant: 'variant-alpha-primary' },
    ],
    fallbackStatusCodes: [429, 503],
    cooldownSeconds: 60,
  },
  config: SAMPLE_MODEL.config!,
  version: '1',
  createdAt: 0,
  updatedAt: 0,
}

const MINIMAL_AGENT: AgentDTO = {
  id: '00000000-0000-4000-8000-000000002007',
  name: 'quick-assistant',
  description: '轻量问答',
  driver: 'builtin',
  systemPrompt: null,
  defaultModelId: '00000000-0000-4000-8000-000000002001',
  variant: 'standard',
  tools: [],
  skillIds: [], useProjectSkills: false,
  subagentIds: [],
  environmentId: null,
  runtime: null,
  model: null,
  effort: null,
  nativeAgent: null,
  launchArgs: [],
  sharedSpaceCount: 0,
  version: '1',
  createdAt: 0,
  updatedAt: 0,
}

const FULL_AGENT: AgentDTO = {
  id: '00000000-0000-4000-8000-000000002008',
  name: 'coding-architect',
  description: '全功能代码与架构分析 Agent',
  driver: 'builtin',
  systemPrompt: null,
  defaultModelId: '00000000-0000-4000-8000-000000002002',
  variant: 'variant-alpha-primary',
  tools: ['read', 'grep', 'shell', 'edit'],
  skillIds: ['dev', 'review', 'test'],
  useProjectSkills: false,
  subagentIds: [
    '00000000-0000-4000-8000-000000002011',
    '00000000-0000-4000-8000-000000002012',
    '00000000-0000-4000-8000-000000002013',
  ],
  environmentId: null,
  runtime: null,
  model: null,
  effort: null,
  nativeAgent: null,
  launchArgs: [],
  sharedSpaceCount: 0,
  version: '1',
  createdAt: 0,
  updatedAt: 0,
}

const EXTRA_AGENT: AgentDTO = {
  ...MINIMAL_AGENT,
  id: '00000000-0000-4000-8000-000000002009',
  name: 'ops-helper',
  description: '运维巡检',
  tools: ['shell'],
  subagentIds: [],
}

function PanelsHarness() {
  const [lastAction, setLastAction] = useState('')

  return (
    <main style={{ padding: 24, display: 'flex', flexDirection: 'column', gap: 32 }}>
      <div id="action-log" data-last-action={lastAction}>
        {lastAction || 'idle'}
      </div>

      <section id="section-models-empty" aria-label="模型空列表">
        <h2>模型（空态）</h2>
        <ModelsPanel
          models={[]}
          deletePending={false}
          onCreate={() => setLastAction('create-model-empty')}
          onEdit={() => {}}
          onDelete={() => {}}
        />
      </section>

      <section id="section-models-populated" aria-label="模型列表">
        <ResourcePageLayout title="模型" total={3} matched={3} busy={false} error={null} mutationError={null}
          search="" onSearchChange={() => {}} create={{ label: '新建模型', onClick: () => setLastAction('create-model-populated') }}
          content={<ModelsPanel
          models={[SAMPLE_MODEL, LONG_MODEL, GROUP_MODEL]}
          deletePending={false}
          onCreate={() => setLastAction('create-model-populated')}
          onEdit={() => {}}
          onDelete={() => {}}
        />} />
      </section>

      <section id="section-providers-empty" aria-label="供应商空列表">
        <h2>供应商（空态）</h2>
        <ProvidersPanel
          providers={[]}
          deletePending={false}
          onCreate={() => setLastAction('create-provider-empty')}
          onEdit={() => {}}
          onDelete={() => {}}
        />
      </section>

      <section id="section-providers-populated" aria-label="供应商列表">
        <ResourcePageLayout title="提供商" total={3} matched={3} busy={false} error={null} mutationError={null}
          search="" onSearchChange={() => {}} create={{ label: '新建提供商', onClick: () => setLastAction('create-provider-populated') }}
          content={<ProvidersPanel
          providers={[SAMPLE_PROVIDER, ALT_PROVIDER, THIRD_PROVIDER]}
          deletePending={false}
          onCreate={() => setLastAction('create-provider-populated')}
          onEdit={() => {}}
          onDelete={() => {}}
        />} />
      </section>

      <section id="section-agents-populated" aria-label="Agent 列表">
        <h2>Agent（有资源卡）</h2>
        <AgentsPanel
          agents={[MINIMAL_AGENT, FULL_AGENT, EXTRA_AGENT]}
          models={[SAMPLE_MODEL, LONG_MODEL, GROUP_MODEL]}
          deletePending={false}
          onCreate={() => setLastAction('create-agent-populated')}
          onEdit={() => {}}
          onDelete={() => {}}
        />
      </section>

      <section id="section-environments-populated" aria-label="环境列表">
        <h2>环境（有资源卡）</h2>
        <ResourceGrid>
          <CreateCard
            title="新建环境"
            subtitle="注册新的本地或远端执行节点"
            onClick={() => setLastAction('create-environment-populated')}
          />
          <ResourceCard
            className="environment-card"
            icon={<Box aria-hidden="true" />}
            title="primary-node"
            subtitle="主构建机"
            badge={<Badge tone="success">就绪</Badge>}
            meta={[
              ['Daemon 版本', '1.3.2'],
              { label: '更新状态', value: '无进行中的更新', wrap: true },
            ]}
            actions={
              <>
                <Button size="compact">
                  <Download aria-hidden="true" />
                  安装 / 覆盖
                </Button>
                <Button variant="secondary" size="compact">
                  <SlidersHorizontal aria-hidden="true" />
                  管理
                </Button>
              </>
            }
          />
          <ResourceCard
            className="environment-card"
            icon={<Box aria-hidden="true" />}
            title="backup-node"
            badge={<Badge tone="warning">离线</Badge>}
            meta={[
              ['Daemon 版本', '未上报'],
              { label: '更新状态', value: '运行时暂不可用，请检查节点连接状态', wrap: true },
            ]}
            actions={
              <>
                <Button size="compact">
                  <Download aria-hidden="true" />
                  安装 / 覆盖
                </Button>
                <Button variant="secondary" size="compact">
                  <SlidersHorizontal aria-hidden="true" />
                  管理
                </Button>
              </>
            }
          />
          <ResourceCard
            className="environment-card"
            icon={<Box aria-hidden="true" />}
            title="minimal-node"
            badge={<Badge tone="info">连接中</Badge>}
            meta={[
              ['Daemon 版本', '1.3.1'],
              { label: '更新状态', value: '无进行中的更新', wrap: true },
            ]}
            actions={
              <>
                <Button size="compact">
                  <Download aria-hidden="true" />
                  安装 / 覆盖
                </Button>
                <Button variant="secondary" size="compact">
                  <SlidersHorizontal aria-hidden="true" />
                  管理
                </Button>
              </>
            }
          />
        </ResourceGrid>
      </section>

      <section id="section-varying-intros" aria-label="不同介绍长度卡片列表">
        <h2>合成不同介绍长度卡片</h2>
        <ResourceGrid>
          <ResourceCard
            className="intro-card-short"
            icon={<Bot aria-hidden="true" />}
            title="短介绍资源"
            subtitle="short"
            meta={[['类型', 'agent']]}
            actions={
              <>
                <Button size="compact" variant="secondary">
                  <Pencil aria-hidden="true" />
                  编辑
                </Button>
                <Button size="compact" variant="secondary" danger>
                  <Trash2 aria-hidden="true" />
                  删除
                </Button>
              </>
            }
          >
            <p style={{ margin: 0 }}>一句话介绍。</p>
          </ResourceCard>
          <ResourceCard
            className="intro-card-medium"
            icon={<Bot aria-hidden="true" />}
            title="中等介绍资源"
            subtitle="medium"
            meta={[['类型', 'model'], ['提供商', 'openai']]}
            actions={
              <>
                <Button size="compact" variant="secondary">
                  <Pencil aria-hidden="true" />
                  编辑
                </Button>
                <Button size="compact" variant="secondary" danger>
                  <Trash2 aria-hidden="true" />
                  删除
                </Button>
              </>
            }
          >
            <p style={{ margin: 0 }}>
              这是一段中等长度的说明文字，用于模拟常见资源卡在两行左右时的内容高度表现。
            </p>
          </ResourceCard>
          <ResourceCard
            className="intro-card-long"
            icon={<Bot aria-hidden="true" />}
            title="超长介绍资源"
            subtitle="long-description"
            meta={[
              ['类型', 'provider'],
              ['超时', '60 秒'],
              ['状态', '可用'],
            ]}
            actions={
              <>
                <Button size="compact" variant="secondary">
                  <Pencil aria-hidden="true" />
                  编辑
                </Button>
                <Button size="compact" variant="secondary" danger>
                  <Trash2 aria-hidden="true" />
                  删除
                </Button>
              </>
            }
          >
            <p style={{ margin: 0 }}>
              这是一段合成的较长介绍内容，用来测试同一资源卡列表在跨行出现多行文本与更多元信息时，所有同行及跨行卡片在桌面端能否随最高卡片自然等高、底部操作按钮保持水平对齐，同时在移动端单列排布下完整展示全部介绍而不被固定高度或横向溢出截断。
            </p>
          </ResourceCard>
          <ResourceCard
            className="intro-card-row2-short"
            icon={<Bot aria-hidden="true" />}
            title="第二行短介绍资源"
            subtitle="row-two-short"
            meta={[['类型', 'environment']]}
            actions={
              <>
                <Button size="compact" variant="secondary">
                  <Pencil aria-hidden="true" />
                  编辑
                </Button>
                <Button size="compact" variant="secondary" danger>
                  <Trash2 aria-hidden="true" />
                  删除
                </Button>
              </>
            }
          >
            <p style={{ margin: 0 }}>第二行短文本。</p>
          </ResourceCard>
        </ResourceGrid>
      </section>
    </main>
  )
}

/**
 * 供应商卡片夹具：只渲染真实 ProviderResourceCard，让卡片整体落在
 * 1440×900 与 390×844 视口内，用于双语卡片文案与布局截图核对。
 */
function ProviderCardHarness() {
  return (
    <main style={{ padding: 24 }}>
      <ResourceGrid>
        <ProviderResourceCard
          provider={SAMPLE_PROVIDER}
          onEdit={() => undefined}
          onDelete={() => undefined}
          deletePending={false}
        />
      </ResourceGrid>
    </main>
  )
}

const FORM_PROVIDER: ProviderDTO = {
  ...SAMPLE_PROVIDER,
  id: '00000000-0000-4000-8000-000000002010',
  name: 'demo-provider',
  description: null,
  baseUrl: 'https://api.example.com/v1',
  promptCacheRetentions: ['NONE'],
}

function ResourceFormsHarness() {
  const [provider, setProvider] = useState({ ...emptyProviderDraft(), name: FORM_PROVIDER.name })
  const [model, setModel] = useState({
    ...emptyModelDraft(FORM_PROVIDER),
    name: 'demo-model',
    modelId: 'wire-model',
  })
  const [agent, setAgent] = useState({ ...emptyAgentDraft(), name: 'demo-agent' })
  return (
    <main style={{ padding: 16, maxWidth: 840, margin: '0 auto' }}>
      <section aria-label="Provider form">
        <ProviderForm draft={provider} mode="edit" fieldErrors={{ baseUrl: '地址无效' }} onChange={setProvider} />
      </section>
      <section aria-label="Model form">
        <ModelForm draft={model} mode="edit" providers={[FORM_PROVIDER]} onChange={setModel} />
      </section>
      <section aria-label="Agent form">
        <AgentForm draft={agent} mode="edit" models={[]} onChange={setAgent} />
      </section>
    </main>
  )
}
