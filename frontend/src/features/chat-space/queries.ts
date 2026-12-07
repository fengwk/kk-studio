/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => ['chat-spaces', 'space', spaceId, 'tree'] as const,
  schedules: (spaceId: string) => ['chat-spaces', 'space', spaceId, 'schedules'] as const,
  agentSummaries: () => ['chat-space-agent-summaries'] as const,
  threadEntries: (threadId: string) => ['chat-space-thread-entries', threadId] as const,
}
