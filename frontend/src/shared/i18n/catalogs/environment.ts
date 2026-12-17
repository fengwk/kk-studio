import type { LocaleCatalog } from '@/shared/i18n/types'

/** 执行环境与 IDE。 */
export const environmentCatalog = {
  'ai.ide.title': {
    'en-US': 'Workspace IDE',
    'zh-CN': '工作区 IDE',
  },
  'ai.ide.insecureContextHint': {
    'en-US': 'Webview features need trusted HTTPS or localhost; core editing is not affected.',
    'zh-CN': 'Webview 功能需要可信 HTTPS 或 localhost；核心编辑不受影响。',
  },
  'ai.ide.dismiss': {
    'en-US': 'Dismiss',
    'zh-CN': '忽略',
  },
  'ai.ide.connecting': {
    'en-US': 'Connecting to the live event stream...',
    'zh-CN': '正在建立实时事件连接…',
  },
  'ai.ide.backoffReconnecting': {
    'en-US': 'Connection lost; reconnecting automatically.',
    'zh-CN': '连接已断开，正在自动重连。',
  },
  'ai.ide.backoffHandshake': {
    'en-US': 'The event connection did not finish its handshake; retrying.',
    'zh-CN': '事件连接握手未完成，正在重试。',
  },
  'ai.ide.backoffLiveness': {
    'en-US': 'The event connection stopped responding; reconnecting.',
    'zh-CN': '事件连接失去响应，正在重连。',
  },
  'ai.ide.backoffServerRestart': {
    'en-US': 'The server is restarting; reconnecting.',
    'zh-CN': '服务正在重启，正在重连。',
  },
  'ai.ide.stoppedProtocol': {
    'en-US': 'The event connection was closed for a protocol error. Reload the page to reconnect.',
    'zh-CN': '事件连接因协议错误被关闭，请刷新页面后重连。',
  },
  'ai.ide.stoppedPolicy': {
    'en-US': 'The event connection was closed for a policy violation. Check your session or permissions and reload the page.',
    'zh-CN': '事件连接因策略限制被关闭，请检查会话或权限后刷新页面。',
  },
  'ai.ide.stoppedManual': {
    'en-US': 'The event connection is stopped.',
    'zh-CN': '事件连接已停止。',
  },
  'ai.ide.storageUnavailable': {
    'en-US': 'Browser storage is unavailable; IDE recovery and last-used state will not persist.',
    'zh-CN': '浏览器存储不可用，IDE 恢复信息与最近使用状态将不会保留。',
  },
  'ai.ide.recoveryUnreadable': {
    'en-US': 'The previous IDE recovery state could not be verified. Its saved history was preserved; do not open a replacement view until you review it.',
    'zh-CN': '无法确认此前的 IDE 恢复状态，已保留原有记录。请先检查恢复记录，再决定是否打开替代视图。',
  },
  'ai.ide.sessionCloned': {
    'en-US': 'This tab uses a separate IDE session.',
    'zh-CN': '此标签页使用独立的 IDE 会话。',
  },
  'ai.ide.waitingReady': {
    'en-US': 'Waiting for the environment and event connection to become ready.',
    'zh-CN': '正在等待环境与事件连接就绪。',
  },
  'ai.ide.reconciling': {
    'en-US': 'Reconciling the authoritative IDE view state.',
    'zh-CN': '正在对账 IDE 权威视图状态。',
  },
  'ai.ide.viewOwnedByOther': {
    'en-US': 'This IDE view belongs to another browser session. Open a new view for this tab.',
    'zh-CN': '该 IDE 视图属于其他浏览器会话，请为当前标签页打开新视图。',
  },
  'ai.ide.cleanupPending': {
    'en-US': 'The IDE view is still being cleaned up. Wait for cleanup or open a new view.',
    'zh-CN': 'IDE 视图仍在清理中，请等待清理完成或打开新视图。',
  },
  'ai.ide.retryClaim': {
    'en-US': 'Reconcile',
    'zh-CN': '对账',
  },
  'ai.ide.viewGone': {
    'en-US': 'The IDE view is gone and was not recreated automatically.',
    'zh-CN': 'IDE 视图已不存在，未自动创建替代视图。',
  },
  'ai.ide.waitingRelease': {
    'en-US': 'Waiting for the previous window to release this view.',
    'zh-CN': '等待上一窗口释放此视图。',
  },
  'ai.ide.chatSpaceAccessRevoked': {
    'en-US': 'Access to this IDE view was revoked. Retry after access is restored.',
    'zh-CN': '此 IDE 视图的访问权限已撤销，请在权限恢复后重试。',
  },
  'ai.ide.openNewView': {
    'en-US': 'Open New View',
    'zh-CN': '新开视图',
  },
  'ai.ide.viewNotReady': {
    'en-US': 'The IDE view is not ready',
    'zh-CN': 'IDE 视图尚未就绪',
  },
  'ai.ide.commandResultUnknown': {
    'en-US': 'The command result is unknown; check the IDE before continuing.',
    'zh-CN': '命令结果未知，请先在 IDE 中确认再继续。',
  },
  'ai.ide.bindingChanged': {
    'en-US': 'The IDE binding changed, so the result was not applied.',
    'zh-CN': 'IDE 绑定已变化，结果未应用。',
  },
  'ai.ide.forceCloseTitle': {
    'en-US': 'Force close IDE view?',
    'zh-CN': '强制关闭 IDE 视图？',
  },
  'ai.ide.forceCloseUnknownMessage': {
    'en-US': 'The close result is unknown. Force closing may discard unsaved changes. Continue?',
    'zh-CN': '关闭结果未知。强制关闭可能丢失未保存的修改，是否继续？',
  },
  'ai.ide.forceCloseControlUnavailableMessage': {
    'en-US': 'The IDE control channel was unavailable, so the close was not sent. Force closing may discard unsaved changes. Continue?',
    'zh-CN': 'IDE 控制通道不可用，关闭请求未发送。强制关闭可能丢失未保存的修改，是否继续？',
  },
  'ai.ide.closeControlUnavailable': {
    'en-US': 'The IDE control channel is unavailable; the close request was not sent.',
    'zh-CN': 'IDE 控制通道不可用，关闭请求未发送。',
  },
  'ai.ide.discardAndClose': {
    'en-US': 'Force Close',
    'zh-CN': '强制关闭',
  },
  'ai.ide.loading': {
    'en-US': 'Connecting to workspace IDE...',
    'zh-CN': '正在连接工作区 IDE...',
  },
  'ai.ide.loadingDocument': {
    'en-US': 'Loading IDE document...',
    'zh-CN': '正在加载 IDE 页面...',
  },
  'ai.ide.initializingWorkbench': {
    'en-US': 'Initializing IDE workbench...',
    'zh-CN': '正在初始化工作台...',
  },
  'ai.ide.workbenchTimeout': {
    'en-US': 'The IDE workbench did not become ready in time.',
    'zh-CN': 'IDE 工作台未在预期时间内就绪。',
  },
  'ai.ide.workbenchLoadFailed': {
    'en-US': 'Failed to load the IDE workbench.',
    'zh-CN': '加载 IDE 工作台失败。',
  },
  'ai.ide.cookieExpired': {
    'en-US': 'The IDE window session expired. Re-enter to continue.',
    'zh-CN': 'IDE 窗口会话已过期，请重新进入以继续。',
  },
  'ai.ide.cookieUnavailable': {
    'en-US': 'Environment connection is temporarily unavailable; waiting to recover.',
    'zh-CN': '环境连接暂不可用，正在等待恢复。',
  },
  'ai.ide.cookieProbeError': {
    'en-US': 'Could not verify the IDE window session.',
    'zh-CN': '未能确认 IDE 窗口会话状态。',
  },
  'ai.ide.reenter': {
    'en-US': 'Re-enter IDE',
    'zh-CN': '重新进入',
  },
  'ai.ide.error': {
    'en-US': 'Failed to open workspace IDE',
    'zh-CN': '打开工作区 IDE 失败',
  },
  'ai.ide.originUnavailable': {
    'en-US': 'The IDE address is not configured for this Studio. Contact your administrator.',
    'zh-CN': '此 Studio 尚未配置 IDE 地址，请联系管理员',
  },
  'ai.ide.capabilityDisabled': {
    'en-US': 'This Daemon does not support the IDE. Upgrade it to open this workspace.',
    'zh-CN': '此 Daemon 不支持 IDE，请升级后再打开工作区。',
  },
  'ai.ide.capabilityDisabledShared': {
    'en-US': "This Environment's Daemon does not support the IDE. Ask the Environment owner to upgrade it.",
    'zh-CN': '此环境的 Daemon 不支持 IDE，请联系环境所有者升级。',
  },
  'ai.ide.changeDirectoryFailed': {
    'en-US': 'Failed to change directory',
    'zh-CN': '切换目录失败',
  },
  'ai.ide.terminalFailed': {
    'en-US': 'Failed to create terminal',
    'zh-CN': '创建终端失败',
  },
  'ai.environment.ide.listLabel': {
    'en-US': 'Environments',
    'zh-CN': '环境列表',
  },
  'ai.environment.connectionIdle': { 'en-US': 'Connection · Idle', 'zh-CN': '连接 · 空闲' },
  'ai.environment.connectionConnecting': { 'en-US': 'Connection · Connecting', 'zh-CN': '连接 · 连接中' },
  'ai.environment.connectionRelay': { 'en-US': 'Connection · Relay', 'zh-CN': '连接 · 中继' },
  'ai.environment.connectionP2p': { 'en-US': 'Connection · P2P', 'zh-CN': '连接 · P2P' },

  'ai.environment.ide.open': {
    'en-US': 'Open VS Code in {{name}}',
    'zh-CN': '在 {{name}} 打开 VS Code',
  },
  'ai.environment.ide.inventory.trigger': {
    'en-US': 'IDE Windows',
    'zh-CN': 'IDE 窗口',
  },
  'ai.environment.ide.inventory.title': {
    'en-US': 'IDE Windows',
    'zh-CN': 'IDE 窗口',
  },
  'ai.environment.ide.inventory.selectEnvironment': {
    'en-US': 'Environment',
    'zh-CN': '选择环境',
  },
  'ai.environment.ide.inventory.refresh': {
    'en-US': 'Refresh',
    'zh-CN': '刷新',
  },
  'ai.environment.ide.inventory.loading': {
    'en-US': 'Loading IDE windows...',
    'zh-CN': '正在读取 IDE 窗口...',
  },
  'ai.environment.ide.inventory.loadFailed': {
    'en-US': 'Failed to load IDE windows',
    'zh-CN': '读取 IDE 窗口失败',
  },
  'ai.environment.ide.inventory.noEnvironment': {
    'en-US': 'No environments available',
    'zh-CN': '暂无可用环境',
  },
  'ai.environment.ide.inventory.empty': {
    'en-US': 'No IDE windows on this environment',
    'zh-CN': '该环境当前没有 IDE 窗口',
  },
  'ai.environment.ide.inventory.listLabel': {
    'en-US': 'IDE windows',
    'zh-CN': 'IDE 窗口列表',
  },
  'ai.environment.ide.inventory.noDirectory': {
    'en-US': 'No folder',
    'zh-CN': '未打开目录',
  },
  'ai.environment.ide.inventory.stateOpen': {
    'en-US': 'Open',
    'zh-CN': '已打开',
  },
  'ai.environment.ide.inventory.stateClosing': {
    'en-US': 'Closing',
    'zh-CN': '关闭中',
  },
  'ai.environment.ide.inventory.currentTab': {
    'en-US': 'Current tab',
    'zh-CN': '当前标签页',
  },
  'ai.environment.ide.inventory.otherTab': {
    'en-US': 'Other tab',
    'zh-CN': '其他标签页',
  },
  'ai.environment.ide.inventory.releaseDeferredBadge': {
    'en-US': 'Draft preserved',
    'zh-CN': '保留草稿',
  },
  'ai.environment.ide.inventory.releaseDeferredReason': {
    'en-US': 'Cleanup deferred because unsaved drafts or unrecoverable editor state may exist.',
    'zh-CN': '存在未保存草稿或暂不可观察的编辑器状态，已延后回收。',
  },
  'ai.environment.ide.inventory.otherTabNotice': {
    'en-US': 'No local connection proof in this tab. Operate from the original tab.',
    'zh-CN': '当前标签页无连接证明，请回到原标签页操作。',
  },
  'ai.environment.ide.inventory.locate': { 'en-US': 'Focus pane', 'zh-CN': '定位到窗格' },
  'ai.environment.ide.inventory.resume': {
    'en-US': 'Resume',
    'zh-CN': '恢复',
  },
  'ai.environment.ide.inventory.normalClose': {
    'en-US': 'Normal close',
    'zh-CN': '正常关闭',
  },
  'ai.environment.ide.inventory.closeFailed': {
    'en-US': 'Failed to close IDE window',
    'zh-CN': '关闭 IDE 窗口失败',
  },
  'ai.environment.status.ready': {
    'en-US': 'Ready',
    'zh-CN': '就绪',
  },
  'ai.environment.status.connecting': {
    'en-US': 'Connecting',
    'zh-CN': '连接中',
  },
  'ai.environment.status.offline': {
    'en-US': 'Offline',
    'zh-CN': '离线',
  },
  'ai.environment.status.unavailable': {
    'en-US': 'Unavailable',
    'zh-CN': '不可用',
  },
  'ai.environment.searchLabel': {
    'en-US': 'Search environments',
    'zh-CN': '搜索环境',
  },
  'ai.environment.searchPlaceholder': {
    'en-US': 'Search environment name or ID',
    'zh-CN': '搜索环境名称或 ID',
  },
  'ai.environment.empty.noMatch': {
    'en-US': 'No matching environments',
    'zh-CN': '暂无匹配环境',
  },
  'ai.environment.loading': {
    'en-US': 'Loading Environments',
    'zh-CN': '正在加载环境',
  },
  'ai.environment.loadFailed': {
    'en-US': 'Failed to load environments',
    'zh-CN': '加载环境失败',
  },
  'ai.environment.refreshFailed': {
    'en-US': 'Refresh failed',
    'zh-CN': '刷新失败',
  },
  'ai.environment.refreshStale': {
    'en-US': 'Refresh failed · Showing last data',
    'zh-CN': '刷新失败 · 显示上次数据',
  },
  'ai.environment.lastDaemonVersion': {
    'en-US': 'Last Daemon version',
    'zh-CN': '上次 Daemon 版本',
  },
  'ai.environment.create': {
    'en-US': 'New Environment',
    'zh-CN': '新建环境',
  },
  'ai.environment.createDescription': {
    'en-US': 'Register execution environment and capabilities',
    'zh-CN': '注册执行环境与运行时能力',
  },
  'ai.environment.name': {
    'en-US': 'Environment Name',
    'zh-CN': '环境名称',
  },
  'ai.environment.namePlaceholder': {
    'en-US': 'e.g. local-dev',
    'zh-CN': '如 local-dev',
  },
  'ai.environment.delete': {
    'en-US': 'Delete Environment',
    'zh-CN': '删除环境',
  },
  'ai.environment.deleteConfirm': {
    'en-US': 'Are you sure you want to delete environment "{{name}}"?',
    'zh-CN': '确认删除环境「{{name}}」？',
  },
  'ai.environment.deleteOnlineGuide': {
    'en-US': 'Environment "{{name}}" is currently online. Uninstall or disconnect the daemon on the host first, then delete the card once it is offline.',
    'zh-CN': '环境「{{name}}」当前在线。请先在本机执行卸载命令断开连接，待状态变为离线后再删除卡片。',
  },
  'ai.environment.deleteOnlineError': {
    'en-US': 'This environment is currently online. Uninstall or disconnect it before deleting.',
    'zh-CN': '该环境当前在线，请先卸载或断开连接后再删除。',
  },
  'ai.environment.uninstall': {
    'en-US': "Uninstall",
    'zh-CN': "卸载",
  },
  'ai.environment.install.os': {
    'en-US': "Operating system",
    'zh-CN': "操作系统",
  },
  'ai.environment.install.uninstallTitle': {
    'en-US': 'Uninstall environment',
    'zh-CN': '卸载环境',
  },
  'ai.environment.install.copyInstall': {
    'en-US': "Copy install command",
    'zh-CN': "复制安装命令",
  },
  'ai.environment.install.copyUninstall': {
    'en-US': "Copy uninstall command",
    'zh-CN': "复制卸载命令",
  },
  'ai.environment.install.notice': {
    'en-US': 'Run the install command in a terminal on the computer you want to connect. Keep this command private.',
    'zh-CN': '在要连接的电脑上打开终端，运行安装命令。请勿分享这条命令。',
  },
  'ai.environment.install.reinstallWarning': {
    'en-US': 'Reinstalling will interrupt tool calls in progress on this computer.',
    'zh-CN': '重新安装会中断这台电脑上正在执行的工具调用。',
  },
  'ai.environment.install.notConnectedYet': {
    'en-US': 'Not connected yet',
    'zh-CN': '尚未连接',
  },
  'ai.environment.install.waitingForConnection': {
    'en-US': 'Waiting for connection…',
    'zh-CN': '正在等待连接…',
  },
  'ai.environment.install.connected': {
    'en-US': 'Connected',
    'zh-CN': '已连接',
  },
  'ai.environment.install.untrustedOrigin': {
    'en-US': 'Run this command on the computer running Studio. To connect another computer, open Studio over HTTPS and copy the command there.',
    'zh-CN': '请在运行 Studio 的电脑上使用此命令。要连接其他电脑，请通过 HTTPS 打开 Studio 后复制命令。',
  },
  'ai.environment.install.untrustedUninstallOrigin': {
    'en-US': 'Run these localhost commands on the Studio host. For other hosts, open Studio over HTTPS and copy the commands there.',
    'zh-CN': '请在 Studio 主机上运行这些 localhost 命令。如需在其他主机上运行，请通过 HTTPS 打开 Studio 后复制命令。',
  },
  'ai.environment.install.copyStudioHostUninstall': {
    'en-US': 'Copy uninstall command for Studio host',
    'zh-CN': '复制用于 Studio 主机的卸载命令',
  },
  'ai.environment.install.commandLabel': {
    'en-US': 'Install command',
    'zh-CN': '安装命令',
  },
  'ai.environment.install.copyCommand': {
    'en-US': 'Copy command',
    'zh-CN': '复制命令',
  },
  'ai.environment.install.useInlineCopy': {
    'en-US': 'Use the copy button next to the command.',
    'zh-CN': '请使用命令旁的复制按钮。',
  },
  'ai.environment.install.uninstallNotice': {
    'en-US': 'Run the command on the host where this environment is installed. The service and program for this environment are removed, while local configuration, credentials and data are kept unless you opt to delete the local card directory. The environment card in Studio is not deleted.',
    'zh-CN': '在安装该环境的主机上执行命令。默认移除服务与程序并保留本地配置、凭据和数据；勾选下方选项会彻底移除本机卡片目录。Studio 中的环境卡片不会删除。',
  },
  'ai.environment.install.deleteCardData': {
    'en-US': 'Also delete local card directory',
    'zh-CN': '同时删除本机卡片目录',
  },
  'ai.environment.install.deleteCardDataWarning': {
    'en-US': 'Permanently removes local configuration, credentials, IDE drafts and all files under this environment directory.',
    'zh-CN': '将彻底删除本机该环境目录下的配置、凭据、IDE 草稿与全部文件。',
  },
  'ai.environment.install.installCopied': {
    'en-US': "Install command copied. It's valid for 30 minutes.",
    'zh-CN': '安装命令已复制，30 分钟内有效。',
  },
  'ai.environment.install.uninstallCopied': {
    'en-US': 'Uninstall command copied.',
    'zh-CN': '卸载命令已复制。',
  },
  'ai.environment.install.clipboardFailed': {
    'en-US': "Copy failed. Check clipboard permissions and retry.",
    'zh-CN': "复制失败，请检查剪贴板权限后重试。",
  },
  'ai.environment.form.agentsPaths': { 'en-US': 'Global AGENTS.md paths', 'zh-CN': '全局 AGENTS.md 路径' },
  'ai.environment.form.agentsPathsHelp': { 'en-US': 'Files are read in order. Missing files are skipped.', 'zh-CN': '按列表顺序读取文件，跳过不存在的文件。' },
  'ai.environment.form.invalidAgentsPath': { 'en-US': 'Enter up to 16 unique absolute or home-relative paths.', 'zh-CN': '请填写最多 16 条不重复的绝对路径或主目录相对路径。' },
  'ai.environment.form.agentsPathError.format': { 'en-US': '“{{entry}}” is not an absolute or home-relative path. Try ~/.agents/AGENTS.md.', 'zh-CN': '“{{entry}}” 不是绝对路径或主目录相对路径。示例：~/.agents/AGENTS.md。' },
  'ai.environment.form.agentsPathError.duplicate': { 'en-US': '“{{entry}}” already exists.', 'zh-CN': '“{{entry}}” 已存在。' },
  'ai.environment.form.agentsPathError.limit': { 'en-US': 'Enter no more than 16 paths.', 'zh-CN': '最多可填写 16 条路径。' },
  'ai.environment.form.agentsPathError.length': { 'en-US': '“{{entry}}” exceeds 4096 characters.', 'zh-CN': '“{{entry}}” 超过 4096 个字符。' },
  'ai.environment.form.localConcurrency': { 'en-US': 'Local Agent concurrency limit', 'zh-CN': '本地 Agent 并发上限' },
  'ai.environment.form.localConcurrencyHelp': {
    'en-US': 'The maximum number of Local Agent tasks that can run at once in this environment. New tasks are rejected at the limit. Idle sessions don’t count.',
    'zh-CN': '此环境可同时运行的本地 Agent 任务数。达到上限后，新任务会被拒绝。空闲会话不占名额。',
  },
  'ai.environment.form.invalidConcurrency': { 'en-US': 'Enter a whole number from 1 to 128.', 'zh-CN': '请输入 1 到 128 之间的整数。' },
  'ai.environment.mcp.servers': { 'en-US': 'MCP servers', 'zh-CN': 'MCP 服务器' },
  'ai.environment.server.name': { 'en-US': 'Name', 'zh-CN': '名称' },
  'ai.environment.server.command': { 'en-US': 'Command', 'zh-CN': '启动命令' },
  'ai.environment.server.remove': { 'en-US': 'Remove {{name}}', 'zh-CN': '删除 {{name}}' },
  'ai.environment.server.enabled': { 'en-US': 'Enabled', 'zh-CN': '启用' },
  'ai.environment.server.enableNamed': { 'en-US': 'Enable {{name}}', 'zh-CN': '启用 {{name}}' },
  'ai.environment.server.unnamed': { 'en-US': 'New server', 'zh-CN': '新服务器' },
  'ai.environment.lsp.add': { 'en-US': 'Add LSP server', 'zh-CN': '添加 LSP 服务器' },
  'ai.environment.lsp.extensions': { 'en-US': 'File extensions', 'zh-CN': '文件后缀' },
  'ai.environment.lsp.rootMarkers': { 'en-US': 'Root markers', 'zh-CN': '项目根标记' },
  'ai.environment.lsp.rootHelp': { 'en-US': 'The outermost folder containing one of these files becomes the project root.', 'zh-CN': '取包含这些文件的最外层目录作为项目根目录。' },
  'ai.environment.lsp.firstMatchMarkers': { 'en-US': 'Fallback markers', 'zh-CN': '就近根标记' },
  'ai.environment.lsp.fallbackHelp': { 'en-US': 'Without a root marker, the nearest folder containing one of these files is used.', 'zh-CN': '没有项目根标记时，取包含这些文件的最近目录。' },
  'ai.environment.lsp.envValue': { 'en-US': 'Value', 'zh-CN': '值' },
  'ai.environment.lsp.invalidEnv': { 'en-US': 'Check the environment variable names and values. Names must be unique.', 'zh-CN': '请检查环境变量的名称和值，名称不能重复。' },
  'ai.environment.lsp.invalidExtension': { 'en-US': 'Enter a valid file extension, such as .java.', 'zh-CN': '请输入有效的文件后缀，例如 .java。' },
  'ai.environment.mcp.description': { 'en-US': 'Description', 'zh-CN': '说明' },
  'ai.environment.mcp.descriptionPlaceholder': { 'en-US': 'e.g. Search and read GitHub repositories', 'zh-CN': '例如：搜索和读取 GitHub 仓库' },
  'ai.environment.mcp.cwd': { 'en-US': 'Working directory', 'zh-CN': '工作目录' },
  'ai.environment.mcp.timeoutSeconds': { 'en-US': 'Timeout (seconds)', 'zh-CN': '超时（秒）' },
  'ai.environment.mcp.includeTools': { 'en-US': 'Allowed tools', 'zh-CN': '可用工具' },
  'ai.environment.mcp.includeToolsHelp': { 'en-US': 'Leave empty to allow all tools.', 'zh-CN': '留空表示全部工具。' },
  'ai.environment.mcp.excludeTools': { 'en-US': 'Blocked tools', 'zh-CN': '禁用工具' },
  'ai.environment.mcp.add': { 'en-US': 'Add MCP server', 'zh-CN': '添加 MCP 服务器' },
  'ai.environment.mcp.invalidServers': { 'en-US': 'Check the highlighted MCP server fields.', 'zh-CN': '请检查标记的 MCP 服务器字段。' },
  'ai.environment.mcp.invalidSecrets': { 'en-US': 'Enter a unique name and a value for each credential.', 'zh-CN': '请为每个凭据填写名称和值，且名称不能重复。' },
  'ai.environment.mcp.duplicateTool': { 'en-US': 'Duplicate tool name "{{entry}}".', 'zh-CN': '工具名「{{entry}}」重复。' },
  'ai.environment.mcp.type': { 'en-US': 'Type', 'zh-CN': '类型' },
  'ai.environment.mcp.stdio': { 'en-US': 'Local command (stdio)', 'zh-CN': '本地命令（stdio）' },
  'ai.environment.mcp.http': { 'en-US': 'Remote server (HTTP)', 'zh-CN': '远程服务（HTTP）' },
  'ai.environment.mcp.env': { 'en-US': 'Environment variables', 'zh-CN': '环境变量' },
  'ai.environment.mcp.headers': { 'en-US': 'Headers', 'zh-CN': '请求头' },
  'ai.environment.mcp.addEnv': { 'en-US': 'Add environment variable', 'zh-CN': '添加环境变量' },
  'ai.environment.mcp.addHeader': { 'en-US': 'Add header', 'zh-CN': '添加请求头' },
  'ai.environment.mcp.key': { 'en-US': 'Key name', 'zh-CN': '键名' },
  'ai.environment.mcp.saved': { 'en-US': 'Saved — leave empty to keep', 'zh-CN': '已保存，留空保持不变' },
  'ai.environment.mcp.notSet': { 'en-US': 'Not set', 'zh-CN': '未设置' },
  'ai.environment.mcp.value': { 'en-US': 'New secret value', 'zh-CN': '新凭据值' },
  'ai.environment.mcp.confirmTitle': { 'en-US': 'Save MCP changes?', 'zh-CN': '保存 MCP 更改？' },
  'ai.environment.mcp.confirmDescription': { 'en-US': 'Saved credentials will be used with the new command or URL. Removed servers and credentials cannot be restored.', 'zh-CN': '修改后，已保存的凭据会用于新的命令或地址；删除的服务器和凭据无法恢复。' },
  'ai.environment.config.title': {
    'en-US': 'Configuration',
    'zh-CN': '配置',
  },
  'ai.environment.config.status': {
    'en-US': 'Configuration status',
    'zh-CN': '配置状态',
  },
  'ai.environment.config.cardVersion': {
    'en-US': 'Card version',
    'zh-CN': '卡片版本',
  },
  'ai.environment.config.appliedVersion': {
    'en-US': 'Applied version',
    'zh-CN': '已应用版本',
  },
  'ai.environment.config.proxy': {
    'en-US': 'Daemon proxy',
    'zh-CN': 'Daemon 代理',
  },
  'ai.environment.config.proxyDirect': {
    'en-US': 'Direct',
    'zh-CN': '直连',
  },
  'ai.environment.config.error': {
    'en-US': 'Application error',
    'zh-CN': '应用错误',
  },
  'ai.environment.config.state.applied': {
    'en-US': 'Applied',
    'zh-CN': '已应用',
  },
  'ai.environment.config.state.pendingApply': {
    'en-US': 'Pending apply',
    'zh-CN': '待应用',
  },
  'ai.environment.config.state.pendingConnect': {
    'en-US': 'Pending connection',
    'zh-CN': '待连接',
  },
  'ai.environment.config.state.failed': {
    'en-US': 'Apply failed',
    'zh-CN': '应用失败',
  },
  'ai.environment.config.state.unknown': {
    'en-US': 'Unknown',
    'zh-CN': '未知',
  },
  'ai.environment.form.edit': {
    'en-US': 'Edit configuration',
    'zh-CN': '编辑配置',
  },
  'ai.environment.form.editTitle': {
    'en-US': 'Edit environment: {{name}}',
    'zh-CN': '编辑环境：{{name}}',
  },
  'ai.environment.form.nameImmutable': {
    'en-US': 'The name is the stable identity and cannot be changed after creation.',
    'zh-CN': '名称是稳定身份，创建后不可修改。',
  },
  'ai.environment.form.note': {
    'en-US': 'Note',
    'zh-CN': '备注',
  },
  'ai.environment.form.notePlaceholder': {
    'en-US': 'e.g. Development workstation',
    'zh-CN': '例如：开发工作站',
  },
  'ai.environment.form.bashExecutable': {
    'en-US': 'Bash executable',
    'zh-CN': 'Bash 可执行文件',
  },
  'ai.environment.form.bashHelp': {
    'en-US': 'Leave empty to use bash from the host PATH.',
    'zh-CN': '留空则使用宿主 PATH 中的 bash。',
  },
  'ai.environment.form.lsp': {
    'en-US': 'LSP servers',
    'zh-CN': 'LSP 服务器',
  },
  'ai.environment.form.proxyUrl': {
    'en-US': 'Daemon proxy',
    'zh-CN': 'Daemon 代理',
  },
  'ai.environment.form.proxyPlaceholder': {
    'en-US': 'http://127.0.0.1:7890',
    'zh-CN': 'http://127.0.0.1:7890',
  },
  'ai.environment.form.proxyHelp': {
    'en-US': 'Leave empty for a direct connection. Only an unauthenticated http://host:port proxy without path, query or fragment is accepted.',
    'zh-CN': '留空表示直连。仅支持无认证的 http://host:port 代理，不接受路径、查询参数或片段。',
  },
  'ai.environment.form.save': {
    'en-US': 'Save configuration',
    'zh-CN': '保存配置',
  },
  'ai.environment.form.create': {
    'en-US': 'Create',
    'zh-CN': '创建',
  },
  'ai.environment.form.invalidName': {
    'en-US': 'The name must be nonblank, at most 64 characters, without a slash or surrounding whitespace.',
    'zh-CN': '名称必须非空、最多 64 字符，且不含斜杠或首尾空白。',
  },
  'ai.environment.form.invalidNote': {
    'en-US': 'The note must be a single nonblank line of at most 512 characters, or empty.',
    'zh-CN': '备注必须为单行、最多 512 字符，或留空。',
  },
  'ai.environment.form.invalidBash': {
    'en-US': 'Bash executable is invalid: it must be nonblank without control characters.',
    'zh-CN': 'Bash 可执行文件无效：不能为空或包含控制字符。',
  },
  'ai.environment.form.invalidProxy': {
    'en-US': 'Daemon proxy is invalid: use http://host:port without credentials, path, query or fragment.',
    'zh-CN': 'Daemon 代理无效：请使用不含凭据、路径、查询参数或片段的 http://host:port。',
  },
  'ai.environment.form.invalidLsp': {
    'en-US': 'LSP servers are invalid: each server needs a valid ID, command and at least one dotted file extension; markers are optional.',
    'zh-CN': 'LSP 服务器配置无效：每个服务器需有合法 ID、命令和至少一个带点的文件后缀；标记可选。',
  },
  'ai.environment.form.invalidConfig': {
    'en-US': 'The Daemon configuration is invalid.',
    'zh-CN': 'Daemon 配置无效。',
  },
  'ai.environment.form.invalidField': {
    'en-US': 'Configuration is invalid: {{field}}',
    'zh-CN': '配置无效：{{field}}',
  },
  'ai.environment.close': {
    'en-US': 'Close',
    'zh-CN': '关闭',
  },
  'ai.environment.lastSeen': {
    'en-US': 'Last seen',
    'zh-CN': '最近活动',
  },
  'ai.environment.capabilities': {
    'en-US': 'Capabilities',
    'zh-CN': '能力',
  },
  'ai.environment.daemonVersion': {
    'en-US': 'Daemon Version',
    'zh-CN': 'Daemon 版本',
  },
  'ai.environment.update': {
    'en-US': 'Update Daemon',
    'zh-CN': '更新 Daemon',
  },
  'ai.environment.updateConfirm': {
    'en-US': 'Update the Daemon for environment "{{name}}" to match this Studio version? The service will restart and reconnect if an update is needed.',
    'zh-CN': '将环境「{{name}}」的 Daemon 更新至与当前 Studio 相同的版本？如需更新，服务将重启并重新连接。',
  },
  'ai.environment.updateStatus': {
    'en-US': 'Update Status',
    'zh-CN': '更新状态',
  },
  'ai.environment.update.none': {
    'en-US': 'No update in progress',
    'zh-CN': '无进行中的更新',
  },
  'ai.environment.update.current': {
    'en-US': 'Daemon version already matches Studio',
    'zh-CN': 'Daemon 版本已与 Studio 一致',
  },
  'ai.environment.update.sentUnconfirmed': {
    'en-US': 'Update request sent; awaiting confirmation',
    'zh-CN': '更新请求已发送，待确认',
  },
  'ai.environment.update.inProgress': {
    'en-US': 'Daemon update in progress',
    'zh-CN': '正在更新 Daemon',
  },
  'ai.environment.update.progressKnownTotal': {
    'en-US': 'Updating to {{targetVersion}} · {{downloaded}} / {{total}} ({{percent}}%)',
    'zh-CN': '正在更新至 {{targetVersion}} · {{downloaded}} / {{total}}（{{percent}}%）',
  },
  'ai.environment.update.progressUnknownTotal': {
    'en-US': 'Updating to {{targetVersion}} · {{downloaded}} downloaded · total size unknown',
    'zh-CN': '正在更新至 {{targetVersion}} · 已下载 {{downloaded}} · 总大小未知',
  },
  'ai.environment.manage': {
    'en-US': 'Manage',
    'zh-CN': '管理',
  },
  'ai.environment.managementTitle': {
    'en-US': 'Manage Environment: {{name}}',
    'zh-CN': '管理环境：{{name}}',
  },
  'ai.environment.runtime.title': {
    'en-US': 'Host Information',
    'zh-CN': '宿主信息',
  },
  'ai.environment.runtime.unavailable': {
    'en-US': 'Status unavailable until the Daemon reconnects',
    'zh-CN': '状态不可用，等待 Daemon 重连',
  },
  'ai.environment.runtime.loading': {
    'en-US': 'Loading runtime status',
    'zh-CN': '正在读取运行状态',
  },
  'ai.environment.runtime.loadFailed': {
    'en-US': 'Failed to read runtime status',
    'zh-CN': '运行状态读取失败',
  },
  'ai.environment.runtime.unreported': {
    'en-US': 'Not reported',
    'zh-CN': '未上报',
  },
  'ai.environment.runtime.operatingSystem': {
    'en-US': 'Operating System',
    'zh-CN': '操作系统',
  },
  'ai.environment.runtime.timeZone': {
    'en-US': 'Timezone',
    'zh-CN': '时区',
  },
  'ai.environment.runtime.userName': {
    'en-US': 'Process User',
    'zh-CN': '进程用户',
  },
  'ai.environment.runtime.homeDirectory': {
    'en-US': 'Home Directory',
    'zh-CN': '用户主目录',
  },
  'ai.environment.runtime.note': {
    'en-US': 'Note',
    'zh-CN': '备注',
  },
  'ai.environment.events.title': {
    'en-US': 'Events',
    'zh-CN': '事件记录',
  },
  'ai.environment.events.empty': {
    'en-US': 'No events recorded',
    'zh-CN': '暂无事件记录',
  },
  'ai.environment.events.loading': {
    'en-US': 'Loading events',
    'zh-CN': '正在读取事件记录',
  },
  'ai.environment.events.loadFailed': {
    'en-US': 'Failed to load events',
    'zh-CN': '事件记录读取失败',
  },
  'ai.environment.events.level.info': {
    'en-US': 'Info',
    'zh-CN': '信息',
  },
  'ai.environment.events.level.warn': {
    'en-US': 'Warning',
    'zh-CN': '警告',
  },
  'ai.environment.events.message.CONNECTING': { 'en-US': 'Daemon connection accepted.', 'zh-CN': '已接受 Daemon 连接。' },
  'ai.environment.events.message.READY': { 'en-US': 'Environment is ready.', 'zh-CN': '环境已就绪。' },
  'ai.environment.events.message.DISCONNECTED': { 'en-US': 'Daemon connection lost.', 'zh-CN': 'Daemon 连接已断开。' },
  'ai.environment.events.message.released': { 'en-US': 'Daemon connection released.', 'zh-CN': '已释放 Daemon 连接。' },
  'ai.environment.events.message.UPDATE_FAILED': { 'en-US': 'Daemon update failed.', 'zh-CN': 'Daemon 更新失败。' },
  'ai.environment.installOverwrite': { 'en-US': 'Install / Overwrite', 'zh-CN': '安装 / 覆盖' },
  'ai.environment.events.type.connecting': {
    'en-US': 'Connecting',
    'zh-CN': '连接中',
  },
  'ai.environment.events.type.ready': {
    'en-US': 'Ready',
    'zh-CN': '已就绪',
  },
  'ai.environment.events.type.disconnected': {
    'en-US': 'Disconnected',
    'zh-CN': '已断开',
  },
  'ai.environment.events.type.updateFailed': {
    'en-US': 'Update failed',
    'zh-CN': '更新失败',
  },
} satisfies LocaleCatalog
