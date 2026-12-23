import { useCallback } from 'react'
import { currentCanvasSnapshot, type CanvasScope } from '@/features/canvas/canvas-controller-scope'
import type { CanvasNodeDraft } from '@/features/canvas/canvas-drafts'
import type { CanvasDraftAck } from '@/features/canvas/canvas-operation-storage'
import { projectCanvasSnapshot, type ResourceNode } from '@/features/canvas/domain'
import type { FunctionConfigSync } from '@/features/canvas/function-config'
import { configToFunctionArgs, createDefaultFunctionConfig } from '@/features/canvas/generation'
import { isNodeCompletelyOutsideGroup } from '@/features/canvas/group-membership'
import {
  deleteGroupCommand,
  deleteNodeCommand,
  deleteSelectionCommands,
  groupBounds,
  groupMemberTransforms,
} from '@/features/canvas/node-commands'
import { groupIdFromFlowId } from '@/features/canvas/projection'
import type { AddMenuAction, CanvasLocalState } from '@/features/canvas/types'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import type {
  CanvasCommandDTO,
  CanvasCommandDeleteGroup,
  CanvasCommandDeleteNode,
  CanvasFunctionDefinitionDTO,
  CanvasSnapshotDTO,
  CanvasTransformDTO,
} from '@/shared/api/generated/contracts'

interface NodeActionsInput {
  scope: CanvasScope
  snapshot: CanvasSnapshotDTO | undefined
  models: CanvasFunctionDefinitionDTO[] | undefined
  state: Pick<CanvasLocalState, 'selectedIds' | 'positionDrafts' | 'drafts'>
  executeCommands: (commands: CanvasCommandDTO[], ack?: CanvasDraftAck[]) => Promise<CanvasSnapshotDTO>
  flushFunctionConfig: FunctionConfigSync['flushFunctionConfig']
  lockFunctionConfigsForDeletion: FunctionConfigSync['lockFunctionConfigsForDeletion']
  setToast: (toast: string) => void
  suggestNodeAlias: (preferred: string) => string
  reserveNodeAlias: (preferred: string) => string
  releaseNodeAlias: (alias: string) => void
  nextTransform: () => CanvasTransformDTO
  dismissDraft: (nodeId: string) => void
  discardPendingMove: (flowId: string) => void
  createTextNode: () => void
}

/**
 * 节点与分组的结构性编辑：创建函数节点、重命名、分组/取消分组、删除选区与节点，以及冲突草稿的「另存为新节点」与重试。
 *
 * 每个操作都携带当前看到的期望值（名称、资源、函数、成员），由服务端 CAS 拒绝陈旧意图；失败已由命令队列转成提示或冲突草稿，这里不再重复处理。
 */
export function useCanvasNodeActions({
  scope,
  snapshot,
  models,
  state,
  executeCommands,
  flushFunctionConfig,
  lockFunctionConfigsForDeletion,
  setToast,
  suggestNodeAlias,
  reserveNodeAlias,
  releaseNodeAlias,
  nextTransform,
  dismissDraft,
  discardPendingMove,
  createTextNode,
}: NodeActionsInput) {
  const { setState } = scope
  const { selectedIds, positionDrafts, drafts } = state
  const { t } = useI18n()

  const renameNode = useCallback((nodeId: string, name: string, expectedName: string) => {
    const normalized = name.trim()
    if (!normalized || normalized === expectedName) {
      return
    }
    void executeCommands([{ type: 'RENAME_NODE', nodeId, expectedName, name: normalized }]).catch(() => undefined)
  }, [executeCommands])

  const createFunctionNode = useCallback((outputKind: 'IMAGE' | 'VIDEO') => {
    const fnDef = models?.find((item) =>
      item.outputs?.some((o) => o.kind === outputKind) && item.available !== false
    ) ?? models?.find((item) => item.outputs?.some((o) => o.kind === outputKind))
    if (!fnDef || fnDef.available === false) {
      setToast(t(outputKind === 'IMAGE' ? 'canvas.catalog.noImageFunction' : 'canvas.catalog.noVideoFunction'))
      return
    }
    const alias = reserveNodeAlias(t(outputKind === 'IMAGE' ? 'canvas.add.imageFunction' : 'canvas.add.videoFunction'))
    const nodeId = createUuid()
    const defaultConfig = createDefaultFunctionConfig(fnDef)
    defaultConfig.prompt = t(outputKind === 'IMAGE' ? 'canvas.generation.defaultImagePrompt' : 'canvas.generation.defaultVideoPrompt')
    void executeCommands([
      { type: 'CREATE_NODE', nodeId, name: alias, transform: nextTransform(), resources: [] },
      {
        type: 'SET_NODE_FUNCTION',
        nodeId,
        expectedFunction: null,
        function: { name: fnDef.name, args: configToFunctionArgs(defaultConfig, fnDef) },
      },
    ]).catch(() => undefined).finally(() => releaseNodeAlias(alias))
  }, [executeCommands, models, nextTransform, releaseNodeAlias, reserveNodeAlias, setToast, t])

  const handleAddAction = useCallback((action: AddMenuAction) => {
    setState((current) => ({ ...current, addMenuOpen: false }))
    if (action === 'text-resource') {
      createTextNode()
    } else if (action === 'image-function') {
      createFunctionNode('IMAGE')
    } else if (action === 'video-function') {
      createFunctionNode('VIDEO')
    }
  }, [createFunctionNode, createTextNode, setState])

  const createGroup = useCallback(() => {
    const projected = snapshot ? projectCanvasSnapshot(snapshot) : null
    const members = selectedIds
      .map((id) => projected?.resourceNodes.find((node) => node.id === id))
      .filter((node): node is ResourceNode => Boolean(node))
    if (members.length === 0 || members.length !== selectedIds.length || members.some((node) => node.groupId)) {
      setToast(t('canvas.toast.selectUngroupedResources'))
      return
    }
    const memberTransforms = groupMemberTransforms(members, positionDrafts)
    const groupId = createUuid()
    void executeCommands([
      {
        type: 'CREATE_GROUP',
        groupId,
        title: t('canvas.group.defaultTitle'),
        transform: groupBounds(memberTransforms),
      },
      ...members.map((node) => ({
        type: 'SET_NODE_GROUP' as const,
        nodeId: node.id,
        expectedGroupId: node.groupId,
        groupId,
      })),
    ]).catch(() => undefined)
  }, [executeCommands, positionDrafts, selectedIds, setToast, snapshot, t])

  const ungroupGroup = useCallback((groupId: string) => {
    const memberNodes = (snapshot?.nodes ?? []).filter((node) => node.groupId === groupId)
    if (memberNodes.length === 0) {
      setToast(t('canvas.toast.groupEmpty'))
      return
    }
    void executeCommands(memberNodes.map((node) => ({
      type: 'SET_NODE_GROUP',
      nodeId: node.id,
      expectedGroupId: groupId,
      groupId: null,
    }))).catch(() => undefined)
  }, [executeCommands, setToast, snapshot?.nodes, t])

  const renameGroup = useCallback((groupId: string, title: string, expectedTitle: string) => {
    const normalized = title.trim()
    if (!normalized || normalized === expectedTitle) {
      return
    }
    void executeCommands([{ type: 'RENAME_GROUP', groupId, expectedTitle, title: normalized }]).catch(() => undefined)
  }, [executeCommands])

  const deleteCommands = useCallback(async (
    commands: (CanvasCommandDeleteGroup | CanvasCommandDeleteNode)[],
    onDeleted?: () => void,
  ) => {
    const canvasId = snapshot?.document.id
    const epoch = scope.canvasEpochRef.current
    const isCurrent = () => scope.isMountedRef.current
      && scope.canvasEpochRef.current === epoch && scope.activeCanvasIdRef.current === canvasId
    if (!isCurrent() || commands.length === 0) {
      return
    }
    const nodeIds = commands.filter((command) => command.type === 'DELETE_NODE').map((command) => command.nodeId)
    const unlock = lockFunctionConfigsForDeletion(nodeIds)
    if (!unlock) {
      return
    }
    try {
      const prepared = await Promise.all(commands.map(async (command) => {
        if (command.type === 'DELETE_NODE') {
          const savedFunction = await flushFunctionConfig(command.nodeId, command.expectedFunction ?? null)
          if (savedFunction !== undefined) {
            // 只接受本次 flush 的 ACK；远端变更仍由点击时冻结的基线裁决。
            return { ...command, expectedFunction: savedFunction }
          }
        }
        return command
      }))
      if (!isCurrent()) {
        return
      }
      await executeCommands(prepared)
      if (isCurrent()) {
        onDeleted?.()
      }
    } catch {
      // 保存或删除失败均由命令队列提示，不继续删除或清理选区。
    } finally {
      unlock()
    }
  }, [executeCommands, flushFunctionConfig, lockFunctionConfigsForDeletion, scope, snapshot?.document.id])

  const deleteGroup = useCallback((groupId: string) => {
    if (snapshot?.groups.some((group) => group.id === groupId)) {
      return deleteCommands([deleteGroupCommand(snapshot, groupId)])
    }
  }, [deleteCommands, snapshot])

  const deleteSelection = useCallback(() => {
    if (snapshot) {
      return deleteCommands(deleteSelectionCommands(snapshot, selectedIds), () => {
        setState((current) => ({ ...current, selectedIds: [], selectedLinks: [] }))
      })
    }
  }, [deleteCommands, selectedIds, setState, snapshot])

  const deleteNode = useCallback((nodeId: string) => {
    const node = snapshot?.nodes.find((item) => item.id === nodeId)
    if (node) {
      return deleteCommands([deleteNodeCommand(node)], () => {
        setState((current) => ({
          ...current,
          selectedIds: current.selectedIds.filter((id) => id !== nodeId),
          selectedLinks: current.selectedLinks.filter((link) => (
            link.sourceNodeId !== nodeId && link.targetNodeId !== nodeId
          )),
        }))
      })
    }
  }, [deleteCommands, setState, snapshot])

  const saveDraftAsNewNode = useCallback(async (nodeId: string) => {
    const draft = drafts[nodeId]
    if (!draft) {
      return
    }
    const newId = createUuid()
    const text = draft.text?.markdown ?? ''
    const commands: CanvasCommandDTO[] = [{
      type: 'CREATE_NODE',
      nodeId: newId,
      name: draft.text?.name ?? suggestNodeAlias(t('canvas.node.newAlias')),
      transform: { ...nextTransform(), ...draft.position },
      resources: text ? [{ type: 'TEXT', name: 'text', textContent: text }] : [],
    }]
    if (draft.function) {
      commands.push({ type: 'SET_NODE_FUNCTION', nodeId: newId, expectedFunction: null, function: draft.function })
    }
    try {
      await executeCommands(commands)
      dismissDraft(nodeId)
      setToast(t('canvas.toast.draftSavedAsNew'))
    } catch {
      setToast(t('canvas.toast.draftSaveAsNewFailed'))
    }
  }, [dismissDraft, drafts, executeCommands, nextTransform, setToast, suggestNodeAlias, t])

  const retryDraft = useCallback(async (draftId: string) => {
    const draft = drafts[draftId]
    const latest = currentCanvasSnapshot(scope, snapshot)
    if (!draft || !latest) {
      return
    }
    const commands = retryDraftCommands(latest, draftId, draft)
    if (!commands) {
      setToast(t('canvas.toast.draftRemoteDeleted'))
      return
    }
    if (commands.length === 0) {
      return
    }
    // 被拒绝的移动仍在待提交批次里且带着旧期望值，由本次重试取代。
    discardPendingMove(draftId)
    try {
      await executeCommands(commands)
      if (scope.draftsRef.current[draftId]?.generation === draft.generation) {
        dismissDraft(draftId)
        setState((current) => current.textEditor?.nodeId === draftId
          ? { ...current, textEditor: null } : current)
      }
      setToast(t('canvas.toast.draftRetrySucceeded'))
    } catch {
      // 命令队列已提示失败；草稿仍在，可再次重试。
    }
  }, [discardPendingMove, dismissDraft, drafts, executeCommands, scope, setState, setToast, snapshot, t])

  return {
    renameNode,
    createFunctionNode,
    handleAddAction,
    createGroup,
    ungroupGroup,
    renameGroup,
    deleteGroup,
    deleteSelection,
    deleteNode,
    saveDraftAsNewNode,
    retryDraft,
  }
}

/** 以最新远端值为期望，把草稿的全部字段转成命令；目标已被删除时返回 null。 */
function retryDraftCommands(
  snapshot: CanvasSnapshotDTO,
  draftId: string,
  draft: CanvasNodeDraft,
): CanvasCommandDTO[] | null {
  const groupId = groupIdFromFlowId(draftId)
  if (groupId) {
    const group = snapshot.groups.find((item) => item.id === groupId)
    if (!group) {
      return null
    }
    return draft.position ? [{
      type: 'UPDATE_GROUP_TRANSFORM',
      groupId,
      expectedTransform: group.transform,
      transform: { ...group.transform, ...draft.position },
    }] : []
  }
  const node = snapshot.nodes.find((item) => item.id === draftId)
  if (!node) {
    return null
  }
  const nodeId = node.id
  const commands: CanvasCommandDTO[] = []
  if (draft.position) {
    const transform = { ...node.transform, ...draft.position }
    commands.push({ type: 'UPDATE_NODE_TRANSFORM', nodeId, expectedTransform: node.transform, transform })
    const group = snapshot.groups.find((item) => item.id === node.groupId)
    if (group && isNodeCompletelyOutsideGroup(transform, group.transform)) {
      commands.push({ type: 'SET_NODE_GROUP', nodeId, expectedGroupId: group.id, groupId: null })
    }
  }
  if (draft.text) {
    commands.push({
      type: 'SET_NODE_RESOURCES',
      nodeId,
      expectedResourceIds: node.resources.map((resource) => resource.id),
      resources: [{ type: 'TEXT', name: 'text', textContent: draft.text.markdown }],
    })
    if (draft.text.name && draft.text.name !== node.name) {
      commands.push({ type: 'RENAME_NODE', nodeId, expectedName: node.name, name: draft.text.name })
    }
  }
  if (draft.function !== undefined) {
    commands.push({
      type: 'SET_NODE_FUNCTION',
      nodeId,
      expectedFunction: node.function,
      function: draft.function,
    })
  }
  return commands
}
