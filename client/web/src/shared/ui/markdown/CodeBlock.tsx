import { Check, CircleAlert, Copy } from 'lucide-react'
import {
  memo,
  useCallback,
  useLayoutEffect,
  useRef,
  useState,
  type ReactNode,
} from 'react'
import { useI18n } from '@/shared/i18n'
import { copyTextToClipboard } from '@/shared/lib/clipboard'
import './code-block.css'

export type CopyButtonProps = {
  source: string
  className?: string
  label?: string
  disabled?: boolean
}

type CopyState = 'idle' | 'copied' | 'failed'

const FEEDBACK_MS: Record<Exclude<CopyState, 'idle'>, number> = { copied: 1500, failed: 3000 }

/** 纯复制按钮（可放在不同层级外壳上）：两种复制路径均失败时原地显示短暂失败状态。 */
export const CopyButton = memo(function CopyButton({
  source,
  className,
  label,
  disabled = false,
}: CopyButtonProps) {
  const { t } = useI18n()
  const [copyState, setCopyState] = useState<CopyState>('idle')
  const [copying, setCopying] = useState(false)
  const pendingRef = useRef<symbol | null>(null)
  const resetTimerRef = useRef<number | null>(null)
  const effectiveLabel = label ?? t('shared.copy')
  const currentLabel = copyState === 'copied'
    ? t('shared.copied')
    : copyState === 'failed' ? t('shared.copyFailed') : effectiveLabel

  useLayoutEffect(() => {
    setCopying(false)
    setCopyState('idle')
    return () => {
      pendingRef.current = null
      if (resetTimerRef.current !== null) {
        window.clearTimeout(resetTimerRef.current)
        resetTimerRef.current = null
      }
    }
  }, [source])

  const onCopy = useCallback(async () => {
    if (disabled || pendingRef.current) {
      return
    }
    const request = Symbol()
    pendingRef.current = request
    setCopying(true)
    setCopyState('idle')
    if (resetTimerRef.current !== null) {
      window.clearTimeout(resetTimerRef.current)
      resetTimerRef.current = null
    }
    const isCurrent = () => pendingRef.current === request
    const ok = await copyTextToClipboard(source, { shouldFallback: isCurrent })
    if (!isCurrent()) {
      return
    }
    pendingRef.current = null
    setCopying(false)
    const outcome: Exclude<CopyState, 'idle'> = ok ? 'copied' : 'failed'
    setCopyState(outcome)
    resetTimerRef.current = window.setTimeout(() => {
      resetTimerRef.current = null
      setCopyState('idle')
    }, FEEDBACK_MS[outcome])
  }, [source, disabled])

  return (
    <button
      type="button"
      className={['md-code-copy', copyState === 'failed' && 'is-copy-failed', className].filter(Boolean).join(' ')}
      aria-label={currentLabel}
      title={currentLabel}
      disabled={disabled || copying}
      onClick={(event) => {
        event.stopPropagation()
        void onCopy()
      }}
    >
      {copyState === 'copied' ? <Check aria-hidden="true" /> : copyState === 'failed' ? <CircleAlert aria-hidden="true" /> : <Copy aria-hidden="true" />}
    </button>
  )
})

/** 悬停右上角复制；用于代码块、图表等任意源码容器 */
export const CopyableShell = memo(function CopyableShell({
  source,
  className,
  children,
  copyLabel,
}: {
  source: string
  className?: string
  children: ReactNode
  copyLabel?: string
}) {
  const { t } = useI18n()

  return (
    <div className={['md-code-shell', className].filter(Boolean).join(' ')}>
      <CopyButton source={source} label={copyLabel ?? t('shared.copyCode')} />
      {children}
    </div>
  )
})

/**
 * fenced 代码块：高亮内容 + 悬停复制源码
 */
export const CodeBlock = memo(function CodeBlock({
  source,
  className,
  children,
}: {
  source: string
  className?: string
  children: ReactNode
}) {
  return (
    <CopyableShell source={source}>
      <pre className="md-code-block">
        <code className={className}>{children}</code>
      </pre>
    </CopyableShell>
  )
})
