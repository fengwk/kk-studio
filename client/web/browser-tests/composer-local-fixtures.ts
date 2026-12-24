import type {
  ChatSpaceDTO,
  HarnessBranchSettingsDTO,
  HarnessSessionEntryDTO,
  HarnessThreadSnapshotDTO,
  HarnessThreadTreeNodeDTO,
} from '@/shared/api/generated/contracts'

export const LOCAL_COMPOSER_SPACE: ChatSpaceDTO = {
  id: '00000000-0000-4000-8000-000000000101',
  title: 'Local source space',
  version: '1',
  treeVersion: '1',
}
export const LOCAL_COMPOSER_ENVIRONMENT_ID = '00000000-0000-4000-8000-000000000103'
export const LOCAL_COMPOSER_TARGET_ENVIRONMENT_ID = '00000000-0000-4000-8000-000000000104'
export const LOCAL_COMPOSER_THREAD_ID = '00000000-0000-4000-8000-000000000105'
export const LOCAL_COMPOSER_SESSION_ID = '00000000-0000-4000-8000-000000000106'
const LOCAL_COMPOSER_TURN_START_ID = '00000000-0000-4000-8000-000000000107'
const LOCAL_COMPOSER_ACTIVE_TURN_START_ID = '00000000-0000-4000-8000-000000000108'
export const LOCAL_COMPOSER_TURN_END_ID = '00000000-0000-4000-8000-000000000109'
export const LOCAL_COMPOSER_GENERATION_ID = '00000000-0000-4000-8000-000000000110'
const LOCAL_COMPOSER_AGENT_ID = '00000000-0000-4000-8000-000000000114'

const LOCAL_COMPOSER_BRANCH_SETTINGS: HarnessBranchSettingsDTO = {
  agentId: LOCAL_COMPOSER_AGENT_ID,
  agentName: 'Local Agent',
  driver: 'local',
  execution: null,
  modelName: null,
  variant: null,
}

const LOCAL_COMPOSER_ENTRY_SETTINGS = {
  agentId: LOCAL_COMPOSER_BRANCH_SETTINGS.agentId,
  agentName: LOCAL_COMPOSER_BRANCH_SETTINGS.agentName,
  execution: LOCAL_COMPOSER_BRANCH_SETTINGS.execution,
}

const createdAt = 1767225600000

function entry(
  entryId: string,
  entryType: HarnessSessionEntryDTO['entryType'],
  payload: unknown,
  parentEntryId: string | null,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: LOCAL_COMPOSER_SESSION_ID,
    parentEntryId,
    entryType,
    payload,
    createdAt,
    usageCost: null,
  }
}

export const LOCAL_COMPOSER_SNAPSHOT: HarnessThreadSnapshotDTO = {
  jobs: [],
  version: '3',
  activeTurnId: LOCAL_COMPOSER_ACTIVE_TURN_START_ID,
  baseEntryId: null,
  thread: {
    threadId: LOCAL_COMPOSER_THREAD_ID,
    parentThreadId: null,
    name: 'Local composer example',
    sessionId: LOCAL_COMPOSER_SESSION_ID,
    headEntryId: '00000000-0000-4000-8000-000000000113',
    rootThreadId: LOCAL_COMPOSER_THREAD_ID,
    yoloEnabled: false,
    nextCommandSequence: '1',
    version: '3',
    status: 'RUNNING',
    executionControl: 'RUNNABLE',
    branchSettings: LOCAL_COMPOSER_BRANCH_SETTINGS,
    contextWindow: 128_000,
    createdAt,
    updatedAt: createdAt,
  },
  entries: [
    entry(LOCAL_COMPOSER_TURN_START_ID, 'TURN_START', {
      reason: 'INPUT',
      settings: LOCAL_COMPOSER_ENTRY_SETTINGS,
      ownerThreadId: LOCAL_COMPOSER_THREAD_ID,
    }, null),
    entry('00000000-0000-4000-8000-000000000111', 'MESSAGE', {
      message: { role: 'USER', contents: [{ type: 'text', text: 'Completed request before the active local turn.' }] },
    }, LOCAL_COMPOSER_TURN_START_ID),
    entry('00000000-0000-4000-8000-000000000112', 'MESSAGE', {
      message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'The previous turn is complete and ready to fork.' }] },
      assistantMetadata: {
        stopReason: 'COMPLETE',
        usage: {
          inputTokens: 24,
          outputTokens: 18,
          cacheReadTokens: 0,
          cacheWriteTokens: 0,
          reasoningTokens: 4,
          providerTotalTokens: 42,
        },
      },
    }, '00000000-0000-4000-8000-000000000111'),
    entry(LOCAL_COMPOSER_TURN_END_ID, 'TURN_END', {
      turnStartEntryId: LOCAL_COMPOSER_TURN_START_ID,
      outcome: 'COMPLETED',
      continueModel: true,
    }, '00000000-0000-4000-8000-000000000112'),
    entry(LOCAL_COMPOSER_ACTIVE_TURN_START_ID, 'TURN_START', {
      reason: 'INPUT',
      settings: LOCAL_COMPOSER_ENTRY_SETTINGS,
      ownerThreadId: LOCAL_COMPOSER_THREAD_ID,
    }, LOCAL_COMPOSER_TURN_END_ID),
    entry('00000000-0000-4000-8000-000000000113', 'MESSAGE', {
      message: { role: 'USER', contents: [{ type: 'text', text: 'Show the active Local assistant output.' }] },
    }, LOCAL_COMPOSER_ACTIVE_TURN_START_ID),
  ],
  queuedCommands: [],
  activeAssistantOutput: {
    generationId: LOCAL_COMPOSER_GENERATION_ID,
    turnStartEntryId: LOCAL_COMPOSER_ACTIVE_TURN_START_ID,
    requestHeadEntryId: '00000000-0000-4000-8000-000000000113',
    status: 'RUNNING',
    attempt: 1,
    sequence: '1',
    contents: [
      { type: 'thinking', text: 'Checking the local project state before replying.' },
      { type: 'text', text: 'The Local assistant is actively composing a response.' },
    ],
    error: null,
    resultEntryId: null,
    createdAt,
    updatedAt: createdAt,
  },
  generationFailures: [],
  toolInvocations: [],
  stopReceipts: [],
  unconfirmedExecutions: [],
}

export const LOCAL_COMPOSER_THREAD_TREE: HarnessThreadTreeNodeDTO[] = [{
  threadId: LOCAL_COMPOSER_THREAD_ID,
  headEntryId: '00000000-0000-4000-8000-000000000113',
  version: '3',
  currentActorId: null,
  kind: 'USER',
  parentThreadId: null,
  name: 'Local composer example',
  agentId: LOCAL_COMPOSER_AGENT_ID,
  agentName: 'Local Agent',
  driver: 'local',
  execution: null,
  modelName: null,
  variant: null,
  status: 'RUNNING',
  executionControl: 'RUNNABLE',
  turnCount: 2,
  toolCallCount: 0,
  outcome: null,
  updatedAt: createdAt,
}]
