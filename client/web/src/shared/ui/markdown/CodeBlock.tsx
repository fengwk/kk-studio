import { Check, CircleAlert, Copy } from 'lucide-react'
import {
  memo,
  useCallback,
  useEffect,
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
  const mountedRef = useRef(true)
  const copyingRef = useRef(false)
  const resetTimerRef = useRef<number | null>(null)
  const effectiveLabel = label ?? t('shared.copy')
  const currentLabel = copyState === 'copied'
    ? t('shared.copied')
    : copyState === 'failed' ? t('shared.copyFailed') : effectiveLabel

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      if (resetTimerRef.current !== null) {
        window.clearTimeout(resetTimerRef.current)
      }
    }
  }, [])

  const onCopy = useCallback(async () => {
    if (disabled || copyingRef.current) {
      return
    }
    copyingRef.current = true
    setCopying(true)
    setCopyState('idle')
    if (resetTimerRef.current !== null) {
      window.clearTimeout(resetTimerRef.current)
      resetTimerRef.current = null
    }
    const ok = await copyTextToClipboard(source, { shouldFallback: () => mountedRef.current })
    copyingRef.current = false
    if (!mountedRef.current) {
      return
    }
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
