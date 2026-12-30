import { useLayoutEffect } from 'react'
import { useQuery } from '@tanstack/react-query'
import { useI18n } from '@/shared/i18n'
import type { PaneRendererProps, PaneRenderers, PaneTarget } from '../pane-target'
import { spaceTreeQuery } from '../space-tree-query'

type ThreadProps = PaneRendererProps<Extract<PaneTarget, { kind: 'thread' }>>

export function BoundThread({ Renderer, sessionId, ...props }: ThreadProps & { Renderer: PaneRenderers['thread']; sessionId: string }) {
  const { t } = useI18n()
  const { data } = useQuery(spaceTreeQuery(props.space.id))
  const session = data?.sessions.find(item => item.id === sessionId)
  const thread = session?.threads.find(item => item.id === props.target.threadId)
  const title = thread ? thread.title || session?.title || session?.cwd || t('space.session') : undefined
  const { onTitleChange } = props
  useLayoutEffect(() => { onTitleChange?.(title) }, [onTitleChange, title])
  if (data && !thread) return <div className="ws-empty-pane">{t('space.unavailable')}</div>
  return <Renderer {...props} />
}
