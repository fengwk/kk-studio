export const relayCatalog = {
  'relay.environment.relayOnly': {
    'en-US': 'Relay only',
    'zh-CN': '仅使用中继',
  },
  'relay.environment.relayOnly.hint': {
    'en-US': 'Disable peer-to-peer connections for this Environment. Transfers and IDE data stay on the relay route.',
    'zh-CN': '关闭此环境的点对点连接。文件传输和 IDE 数据将始终通过中继连接。',
  },
} as const
