import type { LocaleCatalog } from '@/shared/i18n/types'

/** 资源目录：Agent、模型、Provider 与工具。 */
export const resourcesCatalog = {
  'ai.catalog.permission.label': { 'en-US': 'Permissions', 'zh-CN': '权限' },
  'ai.catalog.permission.bypass': { 'en-US': 'Runs directly, without asking', 'zh-CN': '直接执行，不询问' },
  'ai.catalog.permission.approval': { 'en-US': 'Asks before running, unless YOLO is on', 'zh-CN': '执行前询问，开启 YOLO 后直接执行' },
  'ai.catalog.permission.promptsDenied': { 'en-US': 'Operations requiring confirmation are denied', 'zh-CN': '需要确认的操作会被拒绝' },
  'ai.catalog.permission.native': { 'en-US': 'Uses local settings', 'zh-CN': '沿用本机设置' },
  'ai.catalog.subagent.self': { 'en-US': 'Cannot select this Agent itself', 'zh-CN': '不能选择自己' },
  'ai.catalog.subagent.duplicate': { 'en-US': 'An Agent with this name is already selected', 'zh-CN': '已选择同名 Agent' },
  'ai.catalog.emptyAgent': { 'en-US': 'Create your first Agent', 'zh-CN': '新建第一个 Agent' },
  'ai.catalog.emptyAgentHint': { 'en-US': 'Use a built-in Agent with your models, or a local Agent running in an environment.', 'zh-CN': '使用已配置模型的内置 Agent，或在环境中运行的本地 Agent。' },
  'ai.catalog.emptyProvider': { 'en-US': 'Connect your first provider', 'zh-CN': '连接第一个提供商' },
  'ai.catalog.emptyProviderHint': { 'en-US': 'Add the API endpoint and credentials your models will use.', 'zh-CN': '配置模型服务的 API 地址和凭据，供模型调用使用。' },
  'ai.catalog.emptyModel': { 'en-US': 'Add your first model', 'zh-CN': '添加第一个模型' },
  'ai.catalog.emptyModelHint': { 'en-US': 'Choose a provider and define a model for your agents.', 'zh-CN': '选择提供商，配置 Agent 可以使用的模型。' },
  'ai.catalog.resourceType.agent': {
    'en-US': 'Agent',
    'zh-CN': 'Agent',
  },
  'ai.catalog.resourceType.model': {
    'en-US': 'Model',
    'zh-CN': '模型',
  },
  'ai.catalog.resourceType.modelGroup': {
    'en-US': 'Model Group',
    'zh-CN': '模型组',
  },
  'ai.catalog.resourceType.provider': {
    'en-US': 'Provider',
    'zh-CN': '提供商',
  },
  'ai.catalog.createAgent': {
    'en-US': 'New Agent',
    'zh-CN': '新建 Agent',
  },
  'ai.catalog.createPrefix': {
    'en-US': 'Create',
    'zh-CN': '创建',
  },
  'ai.catalog.createModel': {
    'en-US': 'New Model',
    'zh-CN': '新建模型',
  },
  'ai.catalog.createProvider': {
    'en-US': 'New Provider',
    'zh-CN': '新建提供商',
  },
  // 编辑弹窗标题指向具体对象，按 docs/client/web/design-system.md「动作或对象：名称」书写。
  'ai.catalog.editProviderTitle': {
    'en-US': 'Edit Provider: {{name}}',
    'zh-CN': '编辑提供商：{{name}}',
  },
  'ai.catalog.editModelTitle': {
    'en-US': 'Edit Model: {{name}}',
    'zh-CN': '编辑模型：{{name}}',
  },
  'ai.catalog.editModelGroupTitle': {
    'en-US': 'Edit Model Group: {{name}}',
    'zh-CN': '编辑模型组：{{name}}',
  },
  'ai.catalog.editAgentTitle': {
    'en-US': 'Edit Agent: {{name}}',
    'zh-CN': '编辑 Agent：{{name}}',
  },
  'ai.catalog.action.edit': {
    'en-US': 'Edit',
    'zh-CN': '编辑',
  },
  'ai.catalog.action.delete': {
    'en-US': 'Delete',
    'zh-CN': '删除',
  },
  'ai.catalog.action.confirmCreate': {
    'en-US': 'Create',
    'zh-CN': '创建',
  },
  'ai.catalog.action.saveChanges': {
    'en-US': 'Save changes',
    'zh-CN': '保存修改',
  },
  'ai.catalog.action.confirmDelete': {
    'en-US': 'Delete',
    'zh-CN': '删除',
  },
  'ai.catalog.card.effectiveModel': {
    'en-US': 'Effective Model',
    'zh-CN': '生效模型',
  },
  'ai.catalog.card.modelDefaultSuffix': {
    'en-US': ' · model default',
    'zh-CN': ' · 模型默认预设',
  },
  'ai.catalog.card.unknownVariant': {
    'en-US': 'unresolved',
    'zh-CN': '未解析',
  },
  'ai.catalog.card.modelUnconfigured': {
    'en-US': 'Not configured',
    'zh-CN': '未配置',
  },
  'ai.catalog.card.pricing': { 'en-US': 'Pricing', 'zh-CN': '价格' },
  'ai.catalog.card.pricingSummary': {
    'en-US': '{{input}} / 1M input · {{output}} / 1M output · cache write {{cacheWrite}}',
    'zh-CN': '输入 {{input}} / 百万 tokens · 输出 {{output}} / 百万 tokens · 缓存写入 {{cacheWrite}}',
  },
  'ai.catalog.card.type': {
    'en-US': 'Type',
    'zh-CN': '类型',
  },
  'ai.catalog.card.apiKey': {
    'en-US': 'API Key',
    'zh-CN': 'API Key',
  },
  'ai.catalog.card.timeout': {
    'en-US': 'Timeout',
    'zh-CN': '超时',
  },
  'ai.catalog.card.idle': {
    'en-US': 'Idle',
    'zh-CN': '空闲',
  },
  'ai.catalog.card.httpRetry': {
    'en-US': 'HTTP Retry',
    'zh-CN': 'HTTP 重试',
  },
  'ai.catalog.card.httpRetryInherit': {
    'en-US': 'Inherit system',
    'zh-CN': '继承系统',
  },
  'ai.catalog.card.httpRetryDisabled': {
    'en-US': 'Disabled',
    'zh-CN': '禁用',
  },
  'ai.catalog.card.configured': {
    'en-US': 'Configured',
    'zh-CN': '已配置',
  },
  'ai.catalog.card.unconfiguredApiKey': {
    'en-US': 'No API key; requests are unauthenticated',
    'zh-CN': '无 API Key，请求不认证',
  },
  'ai.catalog.card.emptyValue': {
    'en-US': '—',
    'zh-CN': '—',
  },
  'ai.catalog.card.contextLimit': {
    'en-US': 'ctx {{value}}',
    'zh-CN': '上下文 {{value}}',
  },
  'ai.catalog.card.outputLimit': {
    'en-US': 'out {{value}}',
    'zh-CN': '输出 {{value}}',
  },
  'ai.catalog.card.seconds': {
    'en-US': '{{value}}s',
    'zh-CN': '{{value}} 秒',
  },
  'ai.catalog.card.milliseconds': {
    'en-US': '{{value}}ms',
    'zh-CN': '{{value}} 毫秒',
  },
  'ai.catalog.card.toolsAbility': {
    'en-US': 'tools',
    'zh-CN': '工具',
  },
  'ai.catalog.card.reasoningAbility': {
    'en-US': 'reasoning',
    'zh-CN': '推理',
  },
  'ai.catalog.form.name': {
    'en-US': 'Name',
    'zh-CN': '名称',
  },
  'ai.catalog.form.groupNameHint': {
    'en-US': 'Globally unique logical name shared with Models.',
    'zh-CN': '与模型共用的全局唯一逻辑名。',
  },
  'ai.catalog.form.modelKind': {
    'en-US': 'Resource type',
    'zh-CN': '资源类型',
  },
  'ai.catalog.form.groupDescriptionPlaceholder': {
    'en-US': 'Ordered fallback for coding tasks',
    'zh-CN': '按序降级的编码模型组合',
  },
  'ai.catalog.form.groupMembers': {
    'en-US': 'Model list',
    'zh-CN': '模型列表',
  },
  'ai.catalog.form.addGroupMember': {
    'en-US': 'Add model',
    'zh-CN': '添加模型',
  },
  'ai.catalog.form.groupMemberModel': {
    'en-US': 'Member model {{index}}',
    'zh-CN': '成员模型 {{index}}',
  },
  'ai.catalog.form.groupMemberModelPlaceholder': {
    'en-US': 'Select a Model',
    'zh-CN': '选择模型',
  },
  'ai.catalog.form.groupMemberVariant': {
    'en-US': 'Member variant {{index}}',
    'zh-CN': '成员预设 {{index}}',
  },
  'ai.catalog.form.groupMemberVariantPlaceholder': {
    'en-US': 'Select a Variant',
    'zh-CN': '选择模型预设',
  },
  'ai.catalog.form.moveGroupMemberUp': {
    'en-US': 'Move member up',
    'zh-CN': '成员上移',
  },
  'ai.catalog.form.moveGroupMemberDown': {
    'en-US': 'Move member down',
    'zh-CN': '成员下移',
  },
  'ai.catalog.form.removeGroupMember': {
    'en-US': 'Remove member {{index}}',
    'zh-CN': '删除成员 {{index}}',
  },
  'ai.catalog.form.noGroupModels': {
    'en-US': 'No Models yet. Create one on the Models page first.',
    'zh-CN': '暂无模型，请先在模型页创建',
  },
  'ai.catalog.form.groupMembersRequired': {
    'en-US': 'Add at least one model',
    'zh-CN': '请至少添加一个模型',
  },
  'ai.catalog.form.groupSummaryAbilities': {
    'en-US': 'Shared abilities',
    'zh-CN': '共同能力',
  },
  'ai.catalog.form.fallbackStatusCodes': {
    'en-US': 'Immediate fallback status codes',
    'zh-CN': '立即降级状态码',
  },
  'ai.catalog.form.fallbackStatusCodesPlaceholder': {
    'en-US': 'Type a status code...',
    'zh-CN': '输入状态码...',
  },
  'ai.catalog.form.fallbackStatusCodesHint': {
    'en-US': 'HTTP 400–599. Matching responses immediately move to the next member.',
    'zh-CN': 'HTTP 400–599；命中后立即切换到下一成员。',
  },
  'ai.catalog.form.cooldownSeconds': {
    'en-US': 'Cooldown time',
    'zh-CN': '冷却时间',
  },
  'ai.catalog.form.cooldownHint': {
    'en-US': '0: skip only for this call; no cooldown is stored.',
    'zh-CN': '0：仅本次降级，不保存冷却状态。',
  },
  'ai.catalog.card.groupMembers': {
    'en-US': 'Model list',
    'zh-CN': '模型列表',
  },
  'ai.catalog.card.moreMembers': {
    'en-US': '+{{count}} more',
    'zh-CN': '另 {{count}} 个',
  },
  'ai.catalog.card.fallbackStatusCodes': {
    'en-US': 'Immediate fallback codes',
    'zh-CN': '立即降级码',
  },
  'ai.catalog.card.cooldownSeconds': {
    'en-US': 'Cooldown',
    'zh-CN': '冷却时间',
  },
  'ai.catalog.catalog.title': {
    'en-US': 'Catalog defaults',
    'zh-CN': '目录默认参数',
  },
  'ai.catalog.catalog.open': {
    'en-US': 'Get default model parameters',
    'zh-CN': '获取默认模型参数',
  },
  'ai.catalog.catalog.hide': {
    'en-US': 'Hide catalog defaults',
    'zh-CN': '收起目录默认参数',
  },
  'ai.catalog.catalog.searchPlaceholder': {
    'en-US': 'Search catalog models...',
    'zh-CN': '搜索目录模型...',
  },
  'ai.catalog.catalog.refresh': {
    'en-US': 'Refresh',
    'zh-CN': '刷新',
  },
  'ai.catalog.catalog.retry': {
    'en-US': 'Retry',
    'zh-CN': '重试',
  },
  'ai.catalog.catalog.fill': {
    'en-US': 'Fill',
    'zh-CN': '一键填入',
  },
  'ai.catalog.catalog.empty': {
    'en-US': 'No matching catalog models.',
    'zh-CN': '没有匹配的目录模型。',
  },
  'ai.catalog.catalog.loadMore': {
    'en-US': 'Load more',
    'zh-CN': '加载更多',
  },
  'ai.catalog.catalog.unsupportedPricing': {
    'en-US': 'Pricing is not fully supported; existing prices are kept.',
    'zh-CN': '价格未完整支持；保留现有价格。',
  },
  'ai.catalog.catalog.priceSummary': {
    'en-US': 'Input {{input}} / output {{output}} / cache read {{cacheRead}} / cache write {{cacheWrite}} per 1M tokens · {{ranges}} input bands · {{tiers}} service tiers · {{timePeriods}} time periods',
    'zh-CN': '输入 {{input}} / 输出 {{output}} / 缓存读取 {{cacheRead}} / 缓存写入 {{cacheWrite}}（每百万 tokens）· {{ranges}} 个输入档位 · {{tiers}} 个服务档 · {{timePeriods}} 个时段',
  },
  'ai.catalog.catalog.issue.ignoredRegionMultiplier': {
    'en-US': 'Region multipliers ignored; estimated costs may be lower than your actual bill',
    'zh-CN': '已忽略地区倍率，统计费用可能低于实际账单',
  },
  'ai.catalog.catalog.issue.nonTokenCostWebSearch': {
    'en-US': 'Web search surcharges are not included in token prices',
    'zh-CN': '网页搜索附加费用未计入 Token 价格',
  },
  'ai.catalog.form.modelId': {
    'en-US': 'Model ID',
    'zh-CN': '模型 ID',
  },
  'ai.catalog.form.remoteModelsFetch': {
    'en-US': 'Fetch models from Provider',
    'zh-CN': '从提供商拉取模型',
  },
  'ai.catalog.form.remoteModelsLoading': {
    'en-US': 'Fetching models…',
    'zh-CN': '正在拉取模型…',
  },
  'ai.catalog.form.remoteModelsLoaded.one': {
    'en-US': '{{count}} model found; pick it in Model ID.',
    'zh-CN': '找到 {{count}} 个模型，可在模型 ID 中选择。',
  },
  'ai.catalog.form.remoteModelsLoaded.other': {
    'en-US': '{{count}} models found; pick one in Model ID.',
    'zh-CN': '找到 {{count}} 个模型，可在模型 ID 中选择。',
  },
  'ai.catalog.form.remoteModelsEmpty': {
    'en-US': 'The Provider listed no models.',
    'zh-CN': '提供商未列出任何模型。',
  },
  'ai.catalog.form.description': {
    'en-US': 'Description',
    'zh-CN': '说明',
  },
  'ai.catalog.form.descriptionPlaceholder': {
    'en-US': 'Purpose or description',
    'zh-CN': '用途说明',
  },
  'ai.catalog.form.modelDescriptionPlaceholder': {
    'en-US': 'Model description',
    'zh-CN': '模型说明',
  },
  'ai.catalog.form.defaultModel': {
    'en-US': 'Default Model',
    'zh-CN': '默认模型',
  },
  'ai.catalog.form.agentDriver': { 'en-US': 'Driver', 'zh-CN': '驱动' },
  'ai.catalog.form.agentDriverBuiltin': { 'en-US': 'Built-in', 'zh-CN': '内置' },
  'ai.catalog.form.agentDriverLocal': { 'en-US': 'Local runtime', 'zh-CN': '本地运行时' },
  'ai.catalog.form.agentEnvironment': { 'en-US': 'Environment', 'zh-CN': '环境' },
  'ai.catalog.form.agentEnvironmentPlaceholder': { 'en-US': 'Select an environment', 'zh-CN': '选择环境' },
  'ai.catalog.group.builtin': { 'en-US': 'Built-in', 'zh-CN': '内置' },
  'ai.catalog.group.online': { 'en-US': 'Online', 'zh-CN': '在线' },
  'ai.catalog.group.rebind': { 'en-US': 'Rebind these Agents to an environment.', 'zh-CN': '请为这些 Agent 重新绑定环境。' },
  'ai.catalog.form.environmentOffline': { 'en-US': 'Offline', 'zh-CN': '离线' },
  'ai.catalog.form.environmentUnavailable': { 'en-US': 'Environment unavailable', 'zh-CN': '环境不可用' },
  'ai.catalog.form.environmentLoadFailed': { 'en-US': 'Could not load environments', 'zh-CN': '环境加载失败' },
  'ai.catalog.form.noOnlineEnvironments': { 'en-US': 'No online environments are available.', 'zh-CN': '没有可用的在线环境。' },
  'ai.catalog.form.rebindTitle': { 'en-US': 'Change bound environment?', 'zh-CN': '更改绑定的环境？' },
  'ai.catalog.form.rebindDescription': {
    'en-US': '{{name}} will run on {{to}} instead of {{from}}. Runtime, model, effort, native agent, and launch arguments will be cleared. Selected skills are kept.',
    'zh-CN': '{{name}} 将在 {{to}} 上执行，不再使用 {{from}}。运行时、模型、推理强度、原生 Agent 与启动参数将被清空，已选技能将保留。',
  },
  'ai.catalog.form.rebindConfirm': { 'en-US': 'Change environment', 'zh-CN': '更改环境' },
  'ai.catalog.form.runtimeLoadFailed': { 'en-US': 'Could not load local runtimes', 'zh-CN': '运行时加载失败' },
  'ai.catalog.form.runtimeUnavailable': { 'en-US': 'Unavailable', 'zh-CN': '不可用' },
  'ai.catalog.form.runtimeDetectionFailed': { 'en-US': 'Detection failed', 'zh-CN': '检测失败' },
  'ai.catalog.form.noInstalledRuntimes': {
    'en-US': 'No supported runtimes are installed on this Environment.',
    'zh-CN': '此环境没有已安装且受支持的运行时。',
  },
  'ai.catalog.form.runtimeSelectEnvironment': { 'en-US': 'Select an environment first', 'zh-CN': '请先选择环境' },
  'ai.catalog.form.agentRuntime': { 'en-US': 'Runtime', 'zh-CN': '运行时' },
  'ai.catalog.form.agentModel': { 'en-US': 'Runtime model', 'zh-CN': '运行时模型' },
  'ai.catalog.form.agentEffort': { 'en-US': 'Effort', 'zh-CN': '推理强度' },
  'ai.catalog.form.agentNativeAgent': { 'en-US': 'Native agent', 'zh-CN': '原生 Agent' },
  'ai.catalog.form.agentLaunchArgs': { 'en-US': 'Launch arguments', 'zh-CN': '启动参数' },
  'ai.catalog.form.agentLaunchArgsHint': { 'en-US': 'One argument per line. Keep secrets out of arguments.', 'zh-CN': '每行一个参数，请勿在参数中填写秘密。' },
  'ai.catalog.form.moveVariantUp': { 'en-US': 'Move variant {{index}} up', 'zh-CN': '上移变体 {{index}}' },
  'ai.catalog.form.moveVariantDown': { 'en-US': 'Move variant {{index}} down', 'zh-CN': '下移变体 {{index}}' },
  'ai.catalog.form.defaultVariantOverride': {
    'en-US': 'Default Variant Override',
    'zh-CN': '模型预设覆盖',
  },
  'ai.catalog.form.systemPrompt': {
    'en-US': 'System Prompt',
    'zh-CN': '系统提示词',
  },
  'ai.catalog.form.systemPromptPlaceholder': {
    'en-US': 'System prompt',
    'zh-CN': '系统提示词',
  },
  'ai.catalog.form.apiKeyOptional': {
    'en-US': 'API Key',
    'zh-CN': 'API Key',
  },
  'ai.catalog.form.provider': {
    'en-US': 'Provider',
    'zh-CN': '提供商',
  },
  'ai.catalog.form.providerType': {
    'en-US': 'Provider Type',
    'zh-CN': '提供商类型',
  },
  'ai.catalog.form.baseUrl': {
    'en-US': 'Base URL',
    'zh-CN': '基础 URL',
  },
  'ai.catalog.form.modelCallTimeout': {
    'en-US': 'Model Call Timeout (ms)',
    'zh-CN': '模型调用超时（毫秒）',
  },
  'ai.catalog.form.modelCallIdleTimeout': {
    'en-US': 'Model Call Idle Timeout (ms)',
    'zh-CN': '模型调用空闲超时（毫秒）',
  },
  'ai.catalog.form.httpRetryPolicy': {
    'en-US': 'HTTP Retry Policy',
    'zh-CN': 'HTTP 错误重试策略',
  },
  'ai.catalog.form.httpRetryInherit': {
    'en-US': 'Inherit system settings',
    'zh-CN': '继承系统配置',
  },
  'ai.catalog.form.httpRetryCustom': {
    'en-US': 'Custom status codes',
    'zh-CN': '自定义重试名单',
  },
  'ai.catalog.form.httpRetryPlaceholder': {
    'en-US': 'Enter status code (400-599), press Enter or comma',
    'zh-CN': '输入 400-599 状态码，按 Enter 或逗号添加',
  },
  'ai.catalog.form.contextWindow': {
    'en-US': 'Context Window',
    'zh-CN': '上下文窗口',
  },
  'ai.catalog.form.maxOutputTokens': {
    'en-US': 'Max Output Tokens',
    'zh-CN': '最大输出 token 数',
  },
  'ai.catalog.form.inputLimit': {
    'en-US': 'Input Limit',
    'zh-CN': '输入上限',
  },
  'ai.catalog.form.inputLimitPlaceholder': {
    'en-US': 'Uses the context window',
    'zh-CN': '跟随上下文窗口',
  },
  'ai.catalog.form.limit': {
    'en-US': 'Limit',
    'zh-CN': '请求限制',
  },
  'ai.catalog.form.abilities': {
    'en-US': 'Abilities',
    'zh-CN': '功能',
  },
  'ai.catalog.form.tools': {
    'en-US': 'Tools',
    'zh-CN': '工具',
  },
  'ai.catalog.form.reasoning': {
    'en-US': 'Reasoning',
    'zh-CN': '推理',
  },
  'ai.catalog.form.midConversationSystemMessages': {
    'en-US': 'Mid-conversation system messages',
    'zh-CN': '对话中的系统消息更新',
  },
  'ai.catalog.form.messageLevelEffort': {
    'en-US': 'Per-message reasoning effort',
    'zh-CN': '消息级推理强度',
  },
  'ai.catalog.form.inputTypes': {
    'en-US': 'Input types',
    'zh-CN': '输入类型',
  },
  'ai.catalog.form.pricing': {
    'en-US': 'Pricing',
    'zh-CN': '价格',
  },
  'ai.catalog.form.inputPrice': {
    'en-US': 'Input',
    'zh-CN': '输入',
  },
  'ai.catalog.form.outputPrice': {
    'en-US': 'Output',
    'zh-CN': '输出',
  },
  'ai.catalog.form.cacheReadPrice': {
    'en-US': 'Cache Read',
    'zh-CN': '缓存读取',
  },
  'ai.catalog.form.cacheWritePrice': {
    'en-US': 'Cache Write',
    'zh-CN': '缓存写入',
  },
  'ai.catalog.form.reasoningPrice': {
    'en-US': 'Reasoning',
    'zh-CN': '推理',
  },
  'ai.catalog.form.defaultVariant': {
    'en-US': 'Default Variant',
    'zh-CN': '默认预设',
  },
  'ai.catalog.form.presetList': {
    'en-US': 'Preset list',
    'zh-CN': '预设列表',
  },
  'ai.catalog.form.variantId': {
    'en-US': 'Variant ID',
    'zh-CN': '预设 ID',
  },
  'ai.catalog.form.promptCacheRetention': {
    'en-US': 'Prompt Cache Retention',
    'zh-CN': '提示缓存',
  },
  'ai.catalog.form.promptCacheRetentionAria': {
    'en-US': 'Prompt Cache Retention',
    'zh-CN': '提示缓存留存',
  },
  'ai.catalog.form.promptCacheRetentionNone': {
    'en-US': 'Off',
    'zh-CN': '关闭',
  },
  'ai.catalog.form.promptCacheRetentionShort': {
    'en-US': 'Standard',
    'zh-CN': '标准',
  },
  'ai.catalog.form.promptCacheRetentionLong': {
    'en-US': 'Long',
    'zh-CN': '长',
  },
  'ai.catalog.form.reasoningEffort': {
    'en-US': 'Reasoning Effort',
    'zh-CN': '思考强度',
  },
  'ai.catalog.form.reasoningEffortPlaceholder': {
    'en-US': 'Use model default',
    'zh-CN': '使用模型默认',
  },
  'ai.catalog.form.inputLimitHelp': {
    'en-US': 'Caps input per request without changing the context window.',
    'zh-CN': '只限制单次请求的输入，不改变模型上下文窗口。',
  },
  'ai.catalog.form.reasoningEffortHelp': {
    'en-US': 'Enter off to disable reasoning.',
    'zh-CN': '填 off 关闭思考。',
  },
  'ai.catalog.form.protocolOptions': {
    'en-US': 'Protocol Options',
    'zh-CN': '原生协议选项',
  },
  'ai.catalog.form.protocolOptionsPlaceholder': {
    'en-US': '{\n  "temperature": 0.7\n}',
    'zh-CN': '{\n  "temperature": 0.7\n}',
  },
  'ai.catalog.form.protocolOptionsHint': {
    'en-US': 'Optional JSON object (max 65536 UTF-8 bytes). Duplicate keys are rejected on save; numeric text is preserved.',
    'zh-CN': '可留空；JSON 对象最多 65536 UTF-8 字节。保存时拒绝重复键，数字文本原样保留。',
  },
  'ai.catalog.form.useModelDefault': {
    'en-US': 'Use model default',
    'zh-CN': '使用模型默认预设',
  },
  'ai.catalog.form.optionalCredential': {
    'en-US': 'Optional',
    'zh-CN': '可留空',
  },
  'ai.catalog.form.keepCredential': {
    'en-US': 'Leave blank to keep the current key',
    'zh-CN': '留空保留当前密钥',
  },
  'ai.catalog.form.credentialCleared': {
    'en-US': 'Removed when saved',
    'zh-CN': '保存后移除',
  },
  'ai.catalog.form.clearCredential': {
    'en-US': 'Clear saved credential',
    'zh-CN': '清除已保存的凭据',
  },
  'ai.catalog.form.credentialEditHint': {
    'en-US': 'Leave blank to keep the configured API Key; the secret is never echoed.',
    'zh-CN': '留空会保留已配置的 API Key；密钥不会回显。',
  },
  'ai.catalog.form.credentialCreateHint': {
    'en-US': 'Leave blank to call the OpenAI-compatible endpoint without Authorization.',
    'zh-CN': '留空会以无 Authorization 方式请求 OpenAI-compatible 端点。',
  },
  'ai.catalog.form.noCandidateTools': {
    'en-US': 'No tools in the catalog yet',
    'zh-CN': '目录还没有工具',
  },
  'ai.catalog.section.basics': { 'en-US': 'Basic information', 'zh-CN': '基本信息' },
  'ai.catalog.section.limits': { 'en-US': 'Request limits and capabilities', 'zh-CN': '请求限制与能力' },
  'ai.catalog.section.presets': { 'en-US': 'Model presets', 'zh-CN': '模型预设' },
  'ai.catalog.section.pricing': { 'en-US': 'Pricing and rates', 'zh-CN': '价格与费率' },
  'ai.catalog.section.execution': { 'en-US': 'Execution', 'zh-CN': '执行' },
  'ai.catalog.section.prompt': { 'en-US': 'System prompt', 'zh-CN': '系统提示词' },
  // 「子 Agent」是不可拆分的术语，用不换行空格粘连。
  'ai.catalog.section.capabilities': { 'en-US': 'Tools, skills and subagents', 'zh-CN': '工具 / 技能 / 子\u00A0Agent' },
  'ai.catalog.form.agentTools': { 'en-US': 'Tools', 'zh-CN': '工具' },
  'ai.catalog.form.capabilityDetails': { 'en-US': 'Usage details', 'zh-CN': '使用说明' },
  'ai.catalog.form.agentSkills': { 'en-US': 'Skills', 'zh-CN': '技能' },
  'ai.catalog.form.skillsPlaceholder': { 'en-US': 'Select skills', 'zh-CN': '选择技能' },
  'ai.catalog.form.skillsUnsupported': {
    'en-US': 'This runtime does not support KK Skills',
    'zh-CN': '当前运行时不支持 KK Skills',
  },
  'ai.catalog.form.useProjectSkills': { 'en-US': 'Use project skills', 'zh-CN': '使用项目技能' },
  'ai.catalog.form.useProjectSkillsHint': {
    'en-US': 'Also load skills from the working directory. Project skills win when names match.',
    'zh-CN': '同时加载工作目录中的技能，同名时以项目技能为准。',
  },
  'ai.catalog.form.skillsLoading': { 'en-US': 'Loading skills', 'zh-CN': '正在加载技能' },
  'ai.catalog.form.skillsLoadFailed': { 'en-US': 'Could not load the skill library', 'zh-CN': '技能库加载失败' },
  'ai.catalog.form.skillsNoCandidates': { 'en-US': 'No skills in the library', 'zh-CN': '技能库中没有技能' },
  'ai.catalog.form.skillsNoMatches': { 'en-US': 'No matching skills', 'zh-CN': '没有匹配的技能' },
  'ai.catalog.form.skillsClearTitle': { 'en-US': 'Clear skills and switch runtime?', 'zh-CN': '清空技能并切换运行时？' },
  'ai.catalog.form.skillsClearDescription': {
    'en-US': '{{runtime}} does not support KK Skills. Switching clears the selected skills and turns off project skills.',
    'zh-CN': '{{runtime}} 不支持 KK Skills，切换后将清空已选技能并关闭项目技能。',
  },
  'ai.catalog.form.skillsClearConfirm': { 'en-US': 'Clear and switch', 'zh-CN': '清空并切换' },
  'ai.catalog.form.agentSubagents': { 'en-US': 'Subagents', 'zh-CN': '子 Agent' },
  'ai.catalog.form.allowDelegation': { 'en-US': 'Allow cross-session delegation', 'zh-CN': '允许跨会话委派' },
  'ai.catalog.form.allowDelegationHint': {
    'en-US': 'Only when the owner starts this Agent can it write to other sessions in the same space. This setting does not control internal subagents.',
    'zh-CN': '仅当所有者本人启动此 Agent 时，它才能向同一空间的其他会话写入内容。此设置不影响内部子 Agent。',
  },
  'ai.catalog.form.searchTools': { 'en-US': 'Search tools', 'zh-CN': '搜索工具' },
  'ai.catalog.form.searchSubagents': { 'en-US': 'Search subagents', 'zh-CN': '搜索子 Agent' },
  'ai.catalog.form.allCapabilities': { 'en-US': 'All', 'zh-CN': '全部' },
  'ai.catalog.form.selectedCapabilities': { 'en-US': 'Selected', 'zh-CN': '已选' },
  'ai.catalog.form.noMatchingCapabilities': { 'en-US': 'No matching items', 'zh-CN': '没有匹配项' },
  'ai.catalog.form.noCandidateSubagents': {
    'en-US': 'No subagents in the catalog yet',
    'zh-CN': '目录还没有子 Agent',
  },
  'ai.catalog.form.needModel': {
    'en-US': 'Create a Model first to configure an Agent.',
    'zh-CN': '需要先创建模型才能配置 Agent。',
  },
  'ai.catalog.form.unavailable': {
    'en-US': 'Unavailable',
    'zh-CN': '不可用',
  },
  'ai.catalog.form.unavailableIdentityHint': {
    'en-US': 'Unavailable; the original identity is retained when saving other fields.',
    'zh-CN': '不可用；保存其他字段时仍保留原始身份。',
  },
  'ai.catalog.form.maxOutputLimitHint': {
    'en-US': 'Model-level output budget; each request also narrows it by the remaining context.',
    'zh-CN': '模型级输出预算；每次请求还会按剩余上下文收敛。',
  },
  'ai.catalog.form.reasoningPricing': {
    'en-US': 'Independent reasoning pricing',
    'zh-CN': '思考独立定价',
  },
  'ai.catalog.form.weekday.1': {
    'en-US': 'Mon',
    'zh-CN': '周一',
  },
  'ai.catalog.form.weekday.2': {
    'en-US': 'Tue',
    'zh-CN': '周二',
  },
  'ai.catalog.form.weekday.3': {
    'en-US': 'Wed',
    'zh-CN': '周三',
  },
  'ai.catalog.form.weekday.4': {
    'en-US': 'Thu',
    'zh-CN': '周四',
  },
  'ai.catalog.form.weekday.5': {
    'en-US': 'Fri',
    'zh-CN': '周五',
  },
  'ai.catalog.form.weekday.6': {
    'en-US': 'Sat',
    'zh-CN': '周六',
  },
  'ai.catalog.form.weekday.7': {
    'en-US': 'Sun',
    'zh-CN': '周日',
  },
  'ai.catalog.form.pricingUnpriced': {
    'en-US': 'Unpriced',
    'zh-CN': '未定价',
  },
  'ai.catalog.form.pricingBase': { 'en-US': 'Base prices', 'zh-CN': '基础价格' },
  'ai.catalog.form.pricingRanges': { 'en-US': 'Input length prices', 'zh-CN': '输入档位' },
  'ai.catalog.form.pricingTiers': { 'en-US': 'Service tiers', 'zh-CN': '服务档' },
  'ai.catalog.form.pricingTimes': { 'en-US': 'Time periods', 'zh-CN': '时段规则' },
  'ai.catalog.form.pricingMillionTokens': { 'en-US': 'million tokens', 'zh-CN': '百万 tokens' },
  'ai.catalog.form.pricingBasePlan': { 'en-US': 'Base plan', 'zh-CN': '基础方案' },
  'ai.catalog.form.pricingActive': { 'en-US': 'Currently effective', 'zh-CN': '当前生效' },
  'ai.catalog.form.pricingSelectPlan': { 'en-US': 'Price plan', 'zh-CN': '价格方案' },
  'ai.catalog.form.pricingCreateDraft': { 'en-US': 'Create price change', 'zh-CN': '创建调价草稿' },
  'ai.catalog.form.pricingRemoveChange': { 'en-US': 'Remove price change', 'zh-CN': '删除调价' },
  'ai.catalog.form.pricingDuplicateDate': { 'en-US': 'This effective date already has a plan.', 'zh-CN': '该生效日期已有调价方案。' },
  'ai.catalog.form.pricingHistoryWarning': {
    'en-US': 'Editing or removing a plan that has taken effect also recalculates displayed historical costs. Add a future price change to keep past prices unchanged.',
    'zh-CN': '修改或删除已生效的方案也会重新计算历史费用展示。若只调整未来价格，请添加调价。',
  },
  'ai.catalog.form.pricingNotConfigured': { 'en-US': 'No pricing configured', 'zh-CN': '未配置价格' },
  'ai.catalog.form.pricingNotSet': { 'en-US': 'Not set', 'zh-CN': '未设置' },
  'ai.catalog.form.pricingRateRequired': { 'en-US': 'Enter a rate, or 0 for a zero rate.', 'zh-CN': '请输入费率；零价请填 0。' },
  'ai.catalog.form.pricingReasoningRate': { 'en-US': 'Reasoning rate', 'zh-CN': '推理费率' },
  'ai.catalog.form.pricingFactorOverrides': { 'en-US': 'Per-rate factors', 'zh-CN': '按费用项覆盖倍率' },
  'ai.catalog.form.pricingOvernight': { 'en-US': 'Across midnight, this becomes: {{intervals}}', 'zh-CN': '跨午夜后实际生效区间：{{intervals}}' },
  'ai.catalog.form.pricingConfirmSplit': { 'en-US': 'Confirm split', 'zh-CN': '确认拆分' },
  'ai.catalog.form.pricingOverlapTokens': { 'en-US': 'Token range overlaps rule {{rows}}.', 'zh-CN': '输入区间与规则 {{rows}} 重叠。' },
  'ai.catalog.form.pricingRangeOverrideRequired': { 'en-US': 'Set at least one price in this token range.', 'zh-CN': '该输入档位至少需要设置一项价格。' },
  'ai.catalog.form.pricingDuplicateTier': { 'en-US': 'Same service tier as rule {{rows}}.', 'zh-CN': '服务档名称与规则 {{rows}} 重复。' },
  'ai.catalog.form.pricingOverlapTime': { 'en-US': 'Time interval overlaps rule {{rows}}.', 'zh-CN': '生效时段与规则 {{rows}} 重叠。' },
  'ai.catalog.form.pricingTtlInvalid': { 'en-US': 'Enter a positive whole number of seconds.', 'zh-CN': '请输入正整数秒数。' },
  'ai.catalog.form.pricingRatePrecision': { 'en-US': 'Rates support at most {{precision}} significant digits and {{scale}} decimal places.', 'zh-CN': '费率最多支持 {{precision}} 位有效数字和 {{scale}} 位小数。' },
  'ai.catalog.form.pricingRuleLimit': { 'en-US': 'Each price plan supports at most {{max}} rules.', 'zh-CN': '每个价格方案最多支持 {{max}} 条规则。' },
  'ai.catalog.form.pricingTtlLimit': { 'en-US': 'TTL rates support at most {{max}} entries.', 'zh-CN': 'TTL 费率最多支持 {{max}} 项。' },
  'ai.catalog.form.pricingChangeLimit': { 'en-US': 'Scheduled price changes support at most {{max}} entries.', 'zh-CN': '计划调价最多支持 {{max}} 条。' },
  'ai.catalog.form.pricingTtlDuplicate': { 'en-US': 'This TTL duration is repeated.', 'zh-CN': '该 TTL 时长重复。' },
  'ai.catalog.form.pricingPreviewScope': {
    'en-US': 'Preview rates for the entire draft. Request time is in UTC. This does not save prices or run the model.',
    'zh-CN': '按整份价格草稿试算费率。请求时间使用 UTC；试算不会保存价格或调用模型。',
  },
  'ai.catalog.form.pricingPreviewAddTime': { 'en-US': 'Enter request time', 'zh-CN': '补充请求时间' },
  'ai.catalog.form.pricingPreviewAddTier': { 'en-US': 'Enter service tier', 'zh-CN': '补充服务档' },
  'ai.catalog.form.addPricingRange': { 'en-US': 'Add range', 'zh-CN': '添加输入档位' },
  'ai.catalog.form.addPricingTier': { 'en-US': 'Add service tier', 'zh-CN': '添加服务档' },
  'ai.catalog.form.addPricingTime': { 'en-US': 'Add time period', 'zh-CN': '添加时段' },
  'ai.catalog.form.addPricingChange': { 'en-US': 'Add price change', 'zh-CN': '添加调价' },
  'ai.catalog.form.removePricingRule': { 'en-US': 'Remove rule', 'zh-CN': '删除规则' },
  'ai.catalog.form.pricingFactor': { 'en-US': 'All prices ×', 'zh-CN': '所有费用项倍率' },
  'ai.catalog.form.pricingTierName': { 'en-US': 'Service tier', 'zh-CN': '服务档名称' },
  'ai.catalog.form.pricingRange.missingBounds': {
    'en-US': 'Enter a start or end token count.',
    'zh-CN': '请至少填写输入区间的起点或终点。',
  },
  'ai.catalog.form.pricingRange.nonIntegerBounds': {
    'en-US': 'Use whole numbers without leading zeros. The end must be positive.',
    'zh-CN': '请填写不带前导零的非负整数，终点必须大于零。',
  },
  'ai.catalog.form.pricingRange.boundsTooLarge': {
    'en-US': 'Token counts cannot exceed 2147483647.',
    'zh-CN': '输入区间的起点和终点均不能超过 2147483647。',
  },
  'ai.catalog.form.pricingMinTokens': { 'en-US': 'Start (inclusive)', 'zh-CN': '起点（含）' },
  'ai.catalog.form.pricingMaxTokens': { 'en-US': 'End (exclusive)', 'zh-CN': '终点（不含）' },
  'ai.catalog.form.pricingTimezone': { 'en-US': 'Timezone', 'zh-CN': '时区' },
  'ai.catalog.form.pricingStart': { 'en-US': 'Start time', 'zh-CN': '开始时间' },
  'ai.catalog.form.pricingEnd': { 'en-US': 'End time', 'zh-CN': '结束时间' },
  'ai.catalog.form.pricingWeekdays': { 'en-US': 'Weekdays (ISO)', 'zh-CN': '星期（ISO）' },
  'ai.catalog.form.pricingFromDate': { 'en-US': 'Effective from (UTC)', 'zh-CN': '生效日期（UTC）' },
  'ai.catalog.form.pricingPreview': { 'en-US': 'Rate preview', 'zh-CN': '费率试算' },
  'ai.catalog.form.pricingInputTokens': { 'en-US': 'Input tokens', 'zh-CN': '输入 tokens' },
  'ai.catalog.form.pricingServiceTier': { 'en-US': 'Returned service tier', 'zh-CN': '实际返回服务档' },
  'ai.catalog.form.pricingPreviewUnknown': { 'en-US': 'Unable to determine rates.', 'zh-CN': '无法确定费率。' },
  'ai.catalog.form.addPricingTtl': { 'en-US': 'Add TTL price', 'zh-CN': '添加 TTL 写入价' },
  'ai.catalog.form.pricingTtlSeconds': { 'en-US': 'TTL seconds', 'zh-CN': 'TTL 秒数' },
  'ai.catalog.form.pricingTtlMode': { 'en-US': 'Cache write TTL pricing', 'zh-CN': '缓存写入 TTL 定价' },
  'ai.catalog.form.pricingTtlInherit': { 'en-US': 'Inherit', 'zh-CN': '继承' },
  'ai.catalog.form.pricingTtlCustom': { 'en-US': 'Custom TTL prices', 'zh-CN': '自定义 TTL 价格' },
  'ai.catalog.form.pricingTtlUnpartitioned': { 'en-US': 'Unpartitioned', 'zh-CN': '不分档' },
  'ai.catalog.form.reasoningFollowOutput': { 'en-US': 'Follow output price', 'zh-CN': '跟随输出价' },
  'ai.catalog.form.reasoningSeparate': { 'en-US': 'Independent price', 'zh-CN': '独立计价' },
  'ai.catalog.form.pricingImportUnsupported': {
    'en-US': 'Directory pricing was not imported. Your existing price is unchanged.',
    'zh-CN': '目录价格无法等价导入，原有价格已保留。',
  },
  'ai.catalog.form.pricingImportExcluded': {
    'en-US': 'Some directory charges are not included in token prices.',
    'zh-CN': '部分目录费用不属于 token 单价，未计入。',
  },
  'ai.catalog.form.pricingImportNoData': {
    'en-US': 'The directory has no complete price to import.',
    'zh-CN': '目录没有可导入的完整价格。',
  },
  'ai.catalog.form.viewCatalogPrice': { 'en-US': 'View directory price', 'zh-CN': '查看目录价格' },
  'ai.catalog.form.pricingPreviewRun': { 'en-US': 'Preview prices', 'zh-CN': '试算价格' },
  'ai.catalog.form.pricingPreviewInvalidTokens': { 'en-US': 'Enter a non-negative whole token count.', 'zh-CN': '请输入非负整数 token 数。' },
  'ai.catalog.form.pricingPreviewInvalidTime': { 'en-US': 'Enter a valid UTC date and time.', 'zh-CN': '请输入有效的 UTC 日期和时间。' },
  'ai.catalog.form.pricingPreviewResult': { 'en-US': 'Effective prices', 'zh-CN': '生效价格' },
  'ai.catalog.form.pricingPreviewActiveFrom': { 'en-US': 'Price effective from {{date}} (UTC)', 'zh-CN': '价格从 {{date}}（UTC）起生效' },
  'ai.catalog.form.pricingPreviewMatched': { 'en-US': 'Matched rules', 'zh-CN': '命中规则' },
  'ai.catalog.form.pricingPreviewNoRules': { 'en-US': 'No rule matched. Using the effective plan’s base rates.', 'zh-CN': '未命中规则，使用生效方案的基础费率。' },
  'ai.catalog.form.pricingPreviewTime': { 'en-US': 'Request start time (UTC)', 'zh-CN': '请求开始时间（UTC）' },
  'ai.catalog.form.pricingEveryDay': { 'en-US': 'Every day', 'zh-CN': '每天' },
  'ai.catalog.form.modelCapabilitiesLoading': { 'en-US': 'Loading model options…', 'zh-CN': '正在加载模型选项…' },
  'ai.catalog.form.modelCapabilitiesUnavailable': { 'en-US': 'Could not load prompt cache options', 'zh-CN': '无法加载提示缓存选项' },
  'ai.catalog.form.retryModelCapabilities': { 'en-US': 'Retry loading cache options', 'zh-CN': '重试加载缓存选项' },
  'ai.catalog.form.promptCacheRetentionUnavailable': { 'en-US': 'The saved retention differs from this model’s canonical default.', 'zh-CN': '已保存的档位与此模型的规范默认档位不同。' },
  'ai.catalog.form.usePromptCacheDefault': { 'en-US': 'Use server default ({{retention}})', 'zh-CN': '使用服务端默认档位（{{retention}}）' },
  'ai.catalog.form.promptCacheRetentionSelect': { 'en-US': 'Select a supported option', 'zh-CN': '选择支持的选项' },
  'ai.catalog.form.promptCacheOptionTtl': { 'en-US': '{{seconds}} seconds', 'zh-CN': '{{seconds}} 秒' },
  'ai.catalog.form.promptCacheOptionWriteMultiplier': { 'en-US': 'write ×{{multiplier}}', 'zh-CN': '写入 ×{{multiplier}}' },
  'ai.catalog.form.promptCacheProviderManaged': { 'en-US': 'Automatic (managed by provider)', 'zh-CN': '自动（由提供商管理）' },
  'ai.catalog.form.noCacheOverride': { 'en-US': 'None', 'zh-CN': '无' },
  'ai.catalog.form.promptCachePending': { 'en-US': 'Select a provider and enter a model ID to check prompt caching', 'zh-CN': '选择提供商并填写模型 ID 后查看提示缓存能力' },
  'ai.catalog.form.deleteVariant': {
    'en-US': 'Delete Variant',
    'zh-CN': '删除预设',
  },
  'ai.catalog.form.addVariant': {
    'en-US': 'Add Variant',
    'zh-CN': '添加预设',
  },
  'ai.catalog.deleteProviderTitle': {
    'en-US': 'Delete Provider: {{name}}',
    'zh-CN': '删除提供商：{{name}}',
  },
  'ai.catalog.deleteProviderDescription': {
    'en-US': 'Provider {{name}} will be deleted.',
    'zh-CN': '将删除提供商 {{name}}。',
  },
  'ai.catalog.deleteModelTitle': {
    'en-US': 'Delete Model: {{name}}',
    'zh-CN': '删除模型：{{name}}',
  },
  'ai.catalog.deleteModelDescription': {
    'en-US': 'Model {{name}} will be deleted.',
    'zh-CN': '将删除模型 {{name}}。',
  },
  'ai.catalog.card.sharedSpaces': { 'en-US': 'Shared spaces', 'zh-CN': '已共享空间数' },
  'ai.catalog.deleteAgentTitle': {
    'en-US': 'Delete Agent: {{name}}',
    'zh-CN': '删除 Agent：{{name}}',
  },
  'ai.catalog.deleteAgentDescription': {
    'en-US': 'Agent {{name}} will be deleted, its space shares removed, and active executions stopped. Existing session history remains readable.',
    'zh-CN': 'Agent {{name}} 将被删除，空间共享将被移除并停止在途执行；已有会话历史仍可查看。',
  },
  'ai.catalog.validation.saveForm': {
    'en-US': 'Save failed. Check the form and try again.',
    'zh-CN': '保存失败，请检查表单后重试',
  },
  'ai.catalog.validation.reasoningEnabled': {
    'en-US':
      'Reasoning effort must not exceed 64 characters; leave empty to keep provider default.',
    'zh-CN': '思考强度不能超过 64 个字符；留空使用提供商协议的默认值。',
  },
  'ai.catalog.validation.variantAddOne': {
    'en-US': 'Add at least one Variant and enter its ID',
    'zh-CN': '请至少添加一个模型预设，并填写预设 ID',
  },
  'ai.catalog.validation.variantDuplicate': {
    'en-US': 'Variant IDs must be unique',
    'zh-CN': '预设 ID 不能重复',
  },
  'ai.catalog.validation.protocolOptionsInvalidJson': {
    'en-US': 'Variant "{{ id }}" protocolOptions must be valid JSON',
    'zh-CN': '预设「{{ id }}」的原生协议选项必须是有效的 JSON',
  },
  'ai.catalog.validation.protocolOptionsNotObject': {
    'en-US': 'Variant "{{ id }}" protocolOptions must be a JSON object',
    'zh-CN': '预设「{{ id }}」的原生协议选项必须是 JSON 对象',
  },
  'ai.catalog.validation.protocolOptionsTooLarge': {
    'en-US': 'Protocol options must not exceed 65536 UTF-8 bytes',
    'zh-CN': '原生协议选项不能超过 65536 UTF-8 字节',
  },
  'ai.catalog.validation.defaultVariant': {
    'en-US': 'Select a valid default Variant',
    'zh-CN': '请选择一个有效的默认预设',
  },
  'ai.catalog.validation.maxOutputContext': {
    'en-US': 'Max output length cannot exceed the context window',
    'zh-CN': '最大输出长度不能超过上下文窗口',
  },
  'ai.catalog.validation.contextWindow': {
    'en-US': 'Enter a context window between 1 and 2147483647',
    'zh-CN': '上下文窗口须为 1–2147483647 的整数',
  },
  'ai.catalog.validation.maxOutput': {
    'en-US': 'Enter a max output length between 1 and 2147483647',
    'zh-CN': '最大输出长度须为 1–2147483647 的整数',
  },
  'ai.catalog.validation.inputLimit': {
    'en-US': 'Enter an input limit between 1 and 2147483647',
    'zh-CN': '输入上限须为 1–2147483647 的整数',
  },
  'ai.catalog.validation.inputLimitContext': {
    'en-US': 'Input limit cannot exceed the context window',
    'zh-CN': '输入上限不能超过上下文窗口',
  },
  'ai.catalog.validation.inputModality': {
    'en-US': 'Select at least one input type without duplicates; TEXT is recommended',
    'zh-CN': '请至少选择一种输入类型且不重复，建议保留 TEXT',
  },
  'ai.catalog.validation.modelId': {
    'en-US': 'Enter a Model ID',
    'zh-CN': '请填写模型 ID',
  },
  'ai.catalog.validation.pricing': {
    'en-US': 'Check the required rates, pricing rules, and effective dates.',
    'zh-CN': '请检查价格配置：必填费率、定价规则和生效日期。',
  },
  'ai.catalog.validation.duplicateModel': {
    'en-US': 'A model or model group with this name already exists. Choose another name.',
    'zh-CN': '已存在同名模型或模型组，请换一个名称',
  },
  'ai.catalog.validation.duplicateProvider': {
    'en-US': 'A Provider with this name already exists. Choose another name.',
    'zh-CN': '提供商名称已存在，请换一个名称',
  },
  'ai.catalog.validation.duplicateAgent': {
    'en-US': 'An Agent with this name already exists. Choose another name.',
    'zh-CN': 'Agent 名称已存在，请换一个名称',
  },
  'ai.catalog.validation.provider': {
    'en-US': 'Select a Provider',
    'zh-CN': '请选择提供商',
  },
  'ai.catalog.validation.providerBaseUrl': {
    'en-US': 'Enter an http or https URL without a username, password, query, or fragment',
    'zh-CN': '请输入 http 或 https 地址，不要包含用户名、密码、查询参数或片段',
  },
  'ai.catalog.validation.providerTimeout': {
    'en-US': 'Model call timeouts must be positive whole milliseconds',
    'zh-CN': '模型调用超时必须是正整数毫秒',
  },
  'ai.catalog.validation.toolsConflict': {
    'en-US': 'Tool names conflict. Check the selected items.',
    'zh-CN': '工具名称冲突，请检查勾选项',
  },
  'ai.catalog.validation.skillsLimit': {
    'en-US': 'Agent skills must contain at most {{max}} items.',
    'zh-CN': '技能数量最多 {{max}} 个。',
  },
  'ai.catalog.validation.skillsUnsupportedRuntime': {
    'en-US': 'This runtime does not support KK Skills; clear the selected skills and turn off project skills.',
    'zh-CN': '当前运行时不支持 KK Skills，请清空已选技能并关闭项目技能。',
  },
  'ai.catalog.validation.environmentId': {
    'en-US': 'Agent environment is required.',
    'zh-CN': '请为本地 Agent 选择环境。',
  },
  'ai.catalog.validation.capabilityDuplicate': {
    'en-US': '{{kind}} names must be unique: {{names}}',
    'zh-CN': '{{kind}} 名称不能重复：{{names}}',
  },
  'ai.catalog.validation.network': {
    'en-US': 'Network error. Please try again later.',
    'zh-CN': '网络异常，请稍后重试',
  },
  'ai.catalog.validation.unauthorized': {
    'en-US': 'You do not have permission to perform this action.',
    'zh-CN': '没有权限执行此操作',
  },
  'ai.catalog.validation.notFound': {
    'en-US': 'The resource does not exist or has been deleted.',
    'zh-CN': '资源不存在或已被删除',
  },
  'ai.catalog.validation.conflict': {
    'en-US': 'Resource conflict. Refresh and try again.',
    'zh-CN': '资源冲突，请刷新后重试',
  },
  'ai.catalog.validation.server': {
    'en-US': 'The service is temporarily unavailable. Please try again later.',
    'zh-CN': '服务暂时异常，请稍后重试',
  },
  'ai.catalog.validation.providerName': {
    'en-US': 'Enter a Provider name',
    'zh-CN': '请填写提供商名称',
  },
  'ai.catalog.validation.name': {
    'en-US': 'Enter a name',
    'zh-CN': '请填写名称',
  },
  'ai.catalog.validation.addVariant': {
    'en-US': 'Add a Variant',
    'zh-CN': '请添加预设',
  },
  'ai.catalog.validation.defaultVariantField': {
    'en-US': 'Select a default Variant',
    'zh-CN': '请选择默认预设',
  },
  'ai.catalog.validation.modelName': {
    'en-US': 'Enter a Model name',
    'zh-CN': '请填写模型名称',
  },
  'ai.catalog.validation.agentName': {
    'en-US': 'Enter an Agent name',
    'zh-CN': '请填写 Agent 名称',
  },
  'ai.catalog.validation.agentModel': {
    'en-US': 'Select a Model',
    'zh-CN': '请选择模型',
  },
  'ai.catalog.validation.environmentMismatch': {
    'en-US': 'Choose an Agent bound to the target environment.',
    'zh-CN': '请选择绑定到目标环境的 Agent。',
  },
  'ai.catalog.validation.rebindEnvironment': {
    'en-US': 'A local Agent has lost its environment. Rebind it before exporting.',
    'zh-CN': '本地 Agent 绑定的环境已不可用，请重新绑定再导出。',
  },
  'ai.catalog.validation.runtimeUnavailable': {
    'en-US': 'This runtime is missing or unsupported in the selected environment.',
    'zh-CN': '所选环境未安装该运行时，或当前版本不受支持。',
  },
  'ai.catalog.validation.localRuntime': { 'en-US': 'Select a local runtime', 'zh-CN': '请选择本地运行时' },
  'ai.catalog.validation.nativeAgentUnsupported': { 'en-US': 'Native agents are available with Claude.', 'zh-CN': 'Claude 支持设置原生 Agent。' },
  'ai.catalog.validation.launchArgsUnsupported': { 'en-US': 'This runtime does not accept launch arguments.', 'zh-CN': '当前运行时不接受启动参数。' },
  'ai.catalog.validation.groupMembers': {
    'en-US': 'Add at least one model',
    'zh-CN': '请至少添加一个模型',
  },
  'ai.catalog.validation.variantIdLength': {
    'en-US': 'Variant IDs must not exceed 64 characters',
    'zh-CN': '预设 ID 不能超过 64 个字符',
  },
  'ai.catalog.validation.promptCacheRetention': {
    'en-US': 'Select a supported cache retention option for each variant',
    'zh-CN': '请为每个预设选择支持的缓存留存档位',
  },
  'ai.catalog.validation.httpStatusCodes': {
    'en-US': 'HTTP status codes must be integers between 400 and 599 without duplicates',
    'zh-CN': 'HTTP 状态码必须是 400–599 的整数且不能重复',
  },
  'ai.catalog.validation.cooldownSeconds': {
    'en-US': 'Cooldown seconds must be an integer between 0 and 2147483647',
    'zh-CN': '冷却秒数须为 0–2147483647 的整数',
  },
  'ai.catalog.validation.groupMemberInvalid': {
    'en-US': 'Select a model and variant for every member without repeating a pair',
    'zh-CN': '每个成员都须选择模型与预设，且组合不能重复',
  },
  'ai.catalog.validation.businessIdFormat': {
    'en-US': 'ID must be a positive 64-bit decimal string',
    'zh-CN': 'ID 必须是 64 位正整数的规范十进制字符串',
  },
} satisfies LocaleCatalog
