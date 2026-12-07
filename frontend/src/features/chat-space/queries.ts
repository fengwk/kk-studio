/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'tree'] as const,
  schedules: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'schedules'] as const,
  agents: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'agents'] as const,
  agentSummaries: () => ['chat-space-agent-summaries'] as const,
  threadEntries: (threadId: string) => ['chat-space-thread-entries', threadId] as const,
}
