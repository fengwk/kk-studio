import { Fragment, useId, useState } from 'react'
import { ChevronDown, ChevronUp } from 'lucide-react'
import {
  FOOTER_SEGMENT_SEPARATOR,
  buildThreadStatusModel,
  type ThreadStatusModelInput,
} from '@/features/thread/runtime/thread-panel/thread-status-format'
import { useI18n } from '@/shared/i18n'
import './thread-status-footer.css'

export interface ThreadStatusFooterProps extends ThreadStatusModelInput {
  /** 可选受控折叠态（默认展开）；未传时由组件自身持有。 */
  collapsed?: boolean
  onCollapsedChange?: (collapsed: boolean) => void
}

/**
 * 只读事实 Footer：默认展开，提供可键盘访问的折叠按钮；折叠只影响只读状态文本，
 * 不承载任何 Agent/Model/Permission/Notification 或写操作。
 */
export function ThreadStatusFooter({
  collapsed: controlledCollapsed,
  onCollapsedChange,
  ...input
}: ThreadStatusFooterProps) {
  const { t } = useI18n()
  const [uncontrolledCollapsed, setUncontrolledCollapsed] = useState(false)
  const collapsed = controlledCollapsed ?? uncontrolledCollapsed
  const setCollapsed = onCollapsedChange ?? setUncontrolledCollapsed
  const statusLineId = useId()
  const { segments } = buildThreadStatusModel(input)

  // 单行必须保留全部事实，超宽时由 CSS 省略；完整内容仍可通过 hover 读取。
  const lineTitle = segments.map((segment) => segment.title).filter(Boolean).join('\n')
  const toggleLabel = t(collapsed ? 'ai.runtime.footer.expand' : 'ai.runtime.footer.collapse')

  return (
    <footer
      className={collapsed ? 'thread-status-footer is-collapsed' : 'thread-status-footer'}
      aria-label={t('ai.runtime.thread.status')}
    >
      <div
        id={statusLineId}
        className="thread-status-line"
        title={lineTitle}
        hidden={collapsed}
      >
        {segments.map((segment, index) => (
          <Fragment key={segment.key}>
            {index > 0 ? FOOTER_SEGMENT_SEPARATOR : null}
            <span>{segment.text}</span>
          </Fragment>
        ))}
      </div>
      <button
        type="button"
        className="thread-status-toggle"
        aria-expanded={!collapsed}
        aria-controls={statusLineId}
        aria-label={toggleLabel}
        title={toggleLabel}
        onClick={() => setCollapsed(!collapsed)}
      >
        {collapsed ? <ChevronUp size={14} aria-hidden="true" /> : <ChevronDown size={14} aria-hidden="true" />}
      </button>
    </footer>
  )
}
