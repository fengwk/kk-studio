import { MoveHorizontal, X } from 'lucide-react'
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties } from 'react'
import { CanvasFunctionCatalogNotice } from '@/features/canvas/CanvasFunctionCatalogNotice'
import { useCanvasRuntime } from '@/features/canvas/CanvasRuntimeContext'
import type { CanvasSnapshot, ResourceNode } from '@/features/canvas/domain'
import {
  ModelSelect,
  ParameterControls,
  ParameterJsonToggle,
  PromptEditor,
  RawJsonEditor,
} from '@/features/canvas/generation-panel-config'
import { generationPanelPosition } from '@/features/canvas/generation-panel-position'
import { runDisplayLabel, runStatusKey } from '@/features/canvas/generation-panel-labels'
import type { StageMetrics } from '@/features/canvas/types'
import type { StoredCanvasViewport } from '@/features/canvas/viewport-storage'
import { useFunctionConfigDraft } from '@/features/canvas/useFunctionConfigDraft'
import { useLocalPendingRun, type LocalPendingRun } from '@/features/canvas/useLocalPendingRun'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Select } from '@/shared/ui/controls/Select'
import type { SelectOption } from '@/shared/ui/controls/select-option'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { useI18n } from '@/shared/i18n'
import type {
  CanvasFunctionDefinitionDTO,
  CanvasFunctionUnknownResolution,
  CanvasTransformDTO,
} from '@/shared/api/generated/contracts'

import './generation-panel.css'

export interface CanvasGenerationPanelAnchor {
  node: CanvasTransformDTO
  viewport: StoredCanvasViewport
  stage: StageMetrics
}

/**
 * Function 节点的工作台：编辑该节点的函数配置（模型、参数、参考资源、完整 JSON），
 * 展示运行状态，并让用户手动丢弃损坏的本地未决运行记录。
 */
export function CanvasGenerationPanel({
  snapshot,
  node,
  anchor,
}: {
  snapshot: CanvasSnapshot
  node: ResourceNode
  anchor?: CanvasGenerationPanelAnchor
}) {
  const runtime = useCanvasRuntime()
  const { t } = useI18n()
  const { flushFunctionConfig } = runtime

  // 目录状态变化不重置本地未决记录和丢弃确认。
  const [localPending, setLocalPending] = useLocalPendingRun(
    runtime.userId,
    snapshot.document.id,
    node.id,
    runtime.localPendingErrors,
  )
  const [confirmingDiscard, setConfirmingDiscard] = useState(false)

  // 离开面板（卸载、切换选中节点）前冲刷尚未发送的函数配置。
  useEffect(() => () => {
    void flushFunctionConfig(node.id).catch(() => undefined)
  }, [flushFunctionConfig, node.id])

  const [expanded, setExpanded] = useState(false)
  const panelRef = useRef<HTMLElement | null>(null)
  const panelSize = useMeasuredPanelSize(panelRef)
  const panelPosition = useMemo(
    () => (anchor ? anchorPlacement(anchor, panelSize) : null),
    [anchor, panelSize],
  )

  const draft = useFunctionConfigDraft({
    snapshot,
    node,
    models: runtime.models,
    scheduleFunctionConfig: runtime.scheduleFunctionConfig,
    onReferenceLimit: () => runtime.setToast(t('canvas.generation.referenceLimit')),
  })

  const { model } = draft
  if (!node.function) {
    return null
  }

  const active = isRunActive(node)
  const schema = model?.argsSchema as { properties?: { source?: { type?: string } } } | undefined
  const hasSource = schema?.properties?.source?.type === 'resourceReference'
  const sources = hasSource ? snapshot.resourceNodes.filter(item => item.id !== node.id).flatMap(item =>
    item.resources.flatMap((resource, index) => model?.referencePolicy?.allowedKinds.includes(resource.kind)
      ? [{ value: item.id + ':' + index, label: item.name + ' / ' + resource.name,
        reference: { type: 'resource' as const, nodeId: item.id, index } }] : [])) : []
  const source = draft.config.parameters.source as { nodeId?: string; index?: number } | null
  return (
    <section
      className={`generation-panel ${expanded ? 'expanded' : ''}`}
      aria-label={t('canvas.generation.panelAria')}
      data-placement={panelPosition?.placement}
      ref={panelRef}
      style={anchoredStyle(panelPosition)}
      onPointerDown={(event) => event.stopPropagation()}
      onClick={(event) => event.stopPropagation()}
    >
      <PanelHeader
        node={node}
        selector={model && <ModelSelect draft={draft} model={model} disabled={active} />}
        expanded={expanded}
        onToggleExpanded={() => setExpanded((current) => !current)}
        onClose={() => runtime.setSelection([])}
      />
      <div className="generation-panel-body">
      {hasSource && !draft.config.rawArgs && <label className="generation-control">
        <span>{t(model?.name === 'image.crop' ? 'canvas.generation.inputImage' : 'canvas.generation.source')}</span>
        <Select aria-label={t(model?.name === 'image.crop' ? 'canvas.generation.inputImage' : 'canvas.generation.source')} disabled={active || sources.length === 0}
          value={source ? source.nodeId + ':' + source.index : ''} options={sources}
          onChange={value => { const choice = sources.find(item => item.value === value); if (choice) draft.setSource(choice.reference) }} />
      </label>}
      {model ? (
        <>
          {draft.config.rawArgs
            ? <RawJsonEditor draft={draft} />
            : <PromptEditor draft={draft} active={active} />}
          <div className="generation-footer">
            {model.name === 'image.crop' ? <strong>{t('canvas.generation.cropArea')}</strong> : <OutputBadges model={model} />}
            <div className="generation-controls">

              {draft.config.rawArgs ? null : (
                <>
                  <ParameterControls draft={draft} disabled={active} />
                  <ParameterJsonToggle draft={draft} />
                </>
              )}
              <RunFeedback node={node} />
            </div>
          </div>
        </>
      ) : (
        <div className="generation-footer"><CanvasFunctionCatalogNotice showMissing /></div>
      )}
      {node.run?.status === 'UNKNOWN' ? (
        <UnknownResolutionControls key={node.run.requestId} nodeId={node.id} requestId={node.run.requestId} />
      ) : null}
      <LocalPendingRunNotice
        node={node}
        pending={localPending}
        active={active}
        confirmingDiscard={confirmingDiscard}
        onRequestDiscard={() => setConfirmingDiscard(true)}
        onCancelDiscard={() => setConfirmingDiscard(false)}
        onDiscarded={() => {
          setConfirmingDiscard(false)
          setLocalPending(null)
        }}
      />
      </div>
    </section>
  )
}

/** 面板实测尺寸，用于把它锚定到节点下方；首帧在 layout 阶段测量，之后随 ResizeObserver 更新。 */
function useMeasuredPanelSize(panelRef: React.RefObject<HTMLElement | null>) {
  const [size, setSize] = useState({ width: 560, height: 190 })

  useLayoutEffect(() => {
    const element = panelRef.current
    if (!element) {
      return
    }
    const publish = () => {
      const rect = element.getBoundingClientRect()
      if (rect.width > 0 && rect.height > 0) {
        setSize((current) => (
          current.width === rect.width && current.height === rect.height
            ? current
            : { width: rect.width, height: rect.height }
        ))
      }
    }
    publish()
    if (typeof ResizeObserver === 'undefined') {
      return
    }
    const observer = new ResizeObserver(publish)
    observer.observe(element)
    return () => observer.disconnect()
  }, [panelRef])

  return size
}

/** 窄屏（≤1600px）收紧面板与节点的间距，避免小窗口下把面板挤出可视区。 */
function anchorPlacement(
  anchor: CanvasGenerationPanelAnchor,
  panel: { width: number; height: number },
) {
  const compactDesktop = anchor.stage.width <= 1600
  return generationPanelPosition({
    node: anchor.node,
    viewport: anchor.viewport,
    stage: anchor.stage,
    panel,
    gap: compactDesktop ? 8 : undefined,
    padding: compactDesktop ? 4 : undefined,
  })
}

function anchoredStyle(
  position: ReturnType<typeof generationPanelPosition> | null,
): CSSProperties | undefined {
  return position
    ? { bottom: 'auto', left: position.left, top: position.top, transform: 'none' }
    : undefined
}

function isRunActive(node: ResourceNode): boolean {
  return node.run?.status === 'READY' || node.run?.status === 'RUNNING'
}

function PanelHeader({
  node,
  selector,
  expanded,
  onToggleExpanded,
  onClose,
}: {
  node: ResourceNode
  selector: React.ReactNode
  expanded: boolean
  onToggleExpanded: () => void
  onClose: () => void
}) {
  const { t } = useI18n()
  return (
    <div className="generation-panel-head">
      <div>
        <span className="generation-node-kicker">{t('canvas.generation.nodeKicker')}</span>
        {selector || <strong>{node.name}</strong>}
        <span className={`generation-node-status ${node.run?.status.toLowerCase() ?? 'ready'}`}>
          {node.run ? t(runStatusKey(node.run.status)) : t('canvas.generation.status.ready')}
        </span>
      </div>
      <div className="generation-panel-actions">
        <IconButton
          label={t(expanded ? 'canvas.generation.collapse' : 'canvas.generation.expand')}
          size="compact"
          aria-expanded={expanded}
          onClick={onToggleExpanded}
        >
          <MoveHorizontal aria-hidden="true" />
        </IconButton>
        <IconButton
          className="close-panel"
          label={t('canvas.generation.close')}
          size="compact"
          onClick={onClose}
        >
          <X aria-hidden="true" />
        </IconButton>
      </div>
    </div>
  )
}

function OutputBadges({ model }: { model: CanvasFunctionDefinitionDTO }) {
  const { t } = useI18n()
  if (!model.outputs || model.outputs.length === 0) {
    return null
  }
  return (
    <div className="generation-outputs-badge-list" aria-label={t('canvas.generation.outputsAria')}>
      {model.outputs.map((output, index) => (
        <span
          key={index}
          className="generation-output-badge"
          title={output.name ? `${output.name} · ${output.kind}` : output.kind}
        >
          {output.kind}{output.name ? `: ${output.name}` : ''}
        </span>
      ))}
    </div>
  )
}

/** 核查针对当前 request，与核查者的函数目录无关。服务端复核当前资格。 */
function UnknownResolutionControls({ nodeId, requestId }: { nodeId: string; requestId: string }) {
  const runtime = useCanvasRuntime()
  const { t } = useI18n()
  const [resolution, setResolution] = useState<CanvasFunctionUnknownResolution>('RESUME')
  const [verification, setVerification] = useState('')
  const note = verification.trim()
  const options: SelectOption[] = [
    { value: 'RESUME', label: t('canvas.generation.resolution.resume') },
    { value: 'FAILED', label: t('canvas.generation.resolution.failed') },
    { value: 'CANCELLED', label: t('canvas.generation.resolution.cancelled') },
  ]
  return (
    <div
      className="generation-unknown-resolution"
      role="region"
      aria-label={t('canvas.generation.unknownRegionAria')}
    >
      <div className="generation-unknown-title">{t('canvas.generation.unknownTitle')}</div>
      <div className="generation-unknown-controls">
        <Select
          aria-label={t('canvas.generation.verifyDecision')}
          value={resolution}
          options={options}
          onChange={(next) => setResolution(next as CanvasFunctionUnknownResolution)}
        />
        <TextInput
          className="generation-verify-note"
          aria-label={t('canvas.generation.verifyNote')}
          placeholder={t('canvas.generation.verifyNotePlaceholder')}
          value={verification}
          onChange={(event) => setVerification(event.target.value)}
        />
        <Button
          size="compact"
          disabled={!note}
          onClick={() => {
            if (note) {
              void runtime.resolveFunctionRun(nodeId, requestId, resolution, note)
            }
          }}
        >
          {t('canvas.generation.verifySubmit')}
        </Button>
      </div>
    </div>
  )
}

/** 本地未决运行记录的告警与手动丢弃入口：损坏记录可读，但只在用户确认后清理。 */
function LocalPendingRunNotice({
  node,
  pending,
  active,
  confirmingDiscard,
  onRequestDiscard,
  onCancelDiscard,
  onDiscarded,
}: {
  node: ResourceNode
  pending: LocalPendingRun | null
  active: boolean
  confirmingDiscard: boolean
  onRequestDiscard: () => void
  onCancelDiscard: () => void
  onDiscarded: () => void
}) {
  const runtime = useCanvasRuntime()
  const { t } = useI18n()
  if (!pending) {
    return null
  }
  return (
    <>
      <div className="generation-local-pending-error" role="alert" data-testid="local-pending-error">
        <strong>{t('canvas.generation.localPendingTitle')}</strong>
        <p>{t('canvas.generation.localPendingUnreadable')}</p>
        <Button
          variant="secondary"
          size="compact"
          danger
          data-testid="discard-pending-btn"
          disabled={pending.raw === null || active || Boolean(runtime.isNodeInFlight?.(node.id))}
          onClick={onRequestDiscard}
        >
          {t('canvas.generation.discardPending')}
        </Button>
      </div>
      <ConfirmActionModal
        className="modal-touch-target"
        modal={confirmingDiscard ? {
          title: t('canvas.generation.discardConfirmAria'),
          description: t('canvas.generation.discardConfirmText'),
          confirmLabel: t('canvas.generation.discardConfirm'),
          icon: 'delete',
          tone: 'danger',
          onConfirm: () => {
            if (pending.raw !== null && runtime.discardPendingRun(node.id, pending.raw)) {
              onDiscarded()
            }
          },
        } : null}
        pending={false}
        onClose={onCancelDiscard}
      />
    </>
  )
}

function RunFeedback({ node }: { node: ResourceNode }) {
  const { t } = useI18n()
  if (node.run?.status === 'FAILED') {
    return (
      <span className="generation-run-feedback failed" role="alert">
        {node.run.error ?? t('canvas.generation.runFailed')}
      </span>
    )
  }
  if (!node.run) {
    return null
  }
  return (
    <span className={`generation-run-feedback ${node.run.status.toLowerCase()}`}>
      {runDisplayLabel(t, node.run.status, node.run.stage)}
    </span>
  )
}
