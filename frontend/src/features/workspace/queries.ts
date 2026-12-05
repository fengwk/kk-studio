/** React Query keys shared by the workspace shell and the pane renderers. */
export const workspaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => ['chat-spaces', 'space', spaceId, 'tree'] as const,
  schedules: (workspaceId: string) => ['workspaces', workspaceId, 'schedules'] as const,
  scheduleRuns: (workspaceId: string, scheduleId: string, before: string | null) =>
    ['workspaces', workspaceId, 'schedules', scheduleId, 'runs', { before }] as const,
  agentSummaries: () => ['workspace-agent-summaries'] as const,
  threadEntries: (threadId: string) => ['workspace-thread-entries', threadId] as const,
}
