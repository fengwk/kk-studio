import { useEffect } from 'react'
import { useI18n } from '@/shared/i18n'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import type { ResourceModal } from '@/features/catalog/ai-console-types'

/**
 * 把资源写入失败转成用户可读文案并落到编辑器：只显示在模态内，
 * 依赖 locale 以便语言切换后重新渲染已存在的错误。
 */
export function useResourceMutationError(options: {
  modal: ResourceModal | null
  mutationError: unknown
  showFailure: (message: string) => void
}) {
  const { modal, mutationError, showFailure } = options
  const { locale } = useI18n()

  useEffect(() => {
    if (!modal || !mutationError) {
      return
    }
    showFailure(toUserFacingErrorMessage(mutationError, 'ai.catalog.validation.saveForm'))
  }, [modal, mutationError, locale, showFailure])
}
