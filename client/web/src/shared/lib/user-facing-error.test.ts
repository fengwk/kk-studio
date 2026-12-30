import { describe, expect, it } from 'vitest'
import { ApiError, problemError } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'
import { errorDetailMessage, toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'

describe('errorDetailMessage', () => {
  // 测试意图：后端去敏 detail 是最可信的失败原因，优先于通用 message。
  it('prefers the sanitized api detail over the generic message', () => {
    expect(
      errorDetailMessage(
        new ApiError('Request failed', 400, 'validation', undefined, undefined, 'No such file: a.txt'),
      ),
    ).toBe('No such file: a.txt')
  })

  // 测试意图：没有 detail 时依次退回 ApiError/Error 的 message、字符串错误，最后才是 null。
  it('falls back to error messages, strings and finally null', () => {
    expect(errorDetailMessage(new ApiError('Unavailable', 409))).toBe('Unavailable')
    expect(errorDetailMessage(new Error('network down'))).toBe('network down')
    expect(errorDetailMessage('  plain text  ')).toBe('  plain text  ')
    expect(errorDetailMessage(new Error('   '))).toBeNull()
    expect(errorDetailMessage('   ')).toBeNull()
    expect(errorDetailMessage(null)).toBeNull()
    expect(errorDetailMessage(undefined)).toBeNull()
    expect(errorDetailMessage(42)).toBeNull()
  })
})

describe('toUserFacingErrorMessage', () => {
  // 测试意图：HTTP 失败按真实 ApiError 的 status 分类，两个 locale 都有固定文案，
  // 与后端标题文本无关。
  it.each([
    [
      new ApiError('Conflict', 409, 'CONFLICT', undefined, 'LOCAL_ENVIRONMENT_MISMATCH'),
      '请选择绑定到目标环境的 Agent。',
      'Choose an Agent bound to the target environment.',
    ],
    [
      new ApiError('Conflict', 409),
      '资源冲突，请刷新后重试',
      'Resource conflict. Refresh and try again.',
    ],
    [
      new ApiError('Unauthorized', 401),
      '没有权限执行此操作',
      'You do not have permission to perform this action.',
    ],
    [
      new ApiError('Internal Server Error', 500),
      '服务暂时异常，请稍后重试',
      'The service is temporarily unavailable. Please try again later.',
    ],
  ])('classifies %# by status in zh-CN and en-US', (error, zh, en) => {
    setLocale('zh-CN')
    expect(toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')).toBe(zh)
    setLocale('en-US')
    expect(toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')).toBe(en)
  })

  // 测试意图：重名冲突按 code='duplicate' 与后端真实 detail 前缀区分资源种类。
  it.each([
    ['model', 'model name already exists: M', '已存在同名模型或模型组，请换一个名称', 'A model or model group with this name already exists. Choose another name.'],
    ['provider', 'provider name already exists: p', '提供商名称已存在，请换一个名称', 'A Provider with this name already exists. Choose another name.'],
    ['agent', 'Agent name already exists', 'Agent 名称已存在，请换一个名称', 'An Agent with this name already exists. Choose another name.'],
    ['environment', 'environment name already exists', '资源冲突，请刷新后重试', 'Resource conflict. Refresh and try again.'],
  ])('localizes duplicate detail for %s independently of the problem title', async (resource, detail, zh, en) => {
    for (const title of [`${resource} 已存在。`, `The ${resource} already exists.`]) {
      const error = await problemError(Response.json({ title, detail, code: 'duplicate', status: 409 }, {
        status: 409, headers: { 'Content-Type': 'application/problem+json' },
      }))
      setLocale('zh-CN')
      expect(toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')).toBe(zh)
      setLocale('en-US')
      expect(toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')).toBe(en)
    }
  })

  // 测试意图：后端真实存在的工具重名 detail（无 reason）命中冲突文案；同样文本的普通 Error 不冒充后端。
  it('localizes the real backend tools-duplicate detail only for ApiError', () => {
    setLocale('zh-CN')
    const detail = 'agent config tools must not contain duplicates: search'
    const apiError = new ApiError('Bad Request', 400, 'validation', undefined, undefined, detail)
    expect(toUserFacingErrorMessage(apiError, 'ai.catalog.validation.saveForm'))
      .toBe('工具名称冲突，请检查勾选项')
    expect(toUserFacingErrorMessage(new Error(detail), 'ai.catalog.validation.saveForm')).toBe('保存失败，请检查表单后重试')
    expect(toUserFacingErrorMessage(new Error('skills are unavailable'), 'ai.catalog.validation.saveForm')).toBe('保存失败，请检查表单后重试')

    setLocale('en-US')
    expect(toUserFacingErrorMessage(apiError, 'ai.catalog.validation.saveForm'))
      .toBe('Tool names conflict. Check the selected items.')
    expect(toUserFacingErrorMessage(new Error(detail), 'ai.catalog.validation.saveForm'))
      .toBe('Save failed. Check the form and try again.')
  })

  // 测试意图：未单独分类的 4xx 直接展示后端去敏 detail，无 detail 时使用调用方指定的兜底文案。
  it('shows backend detail verbatim for unmapped 4xx and uses the caller fallback when there is no detail', () => {
    setLocale('zh-CN')
    const validation = new ApiError(
      'Bad Request', 400, 'validation', undefined, undefined,
      'invalid agent model: config.limit.context must be a positive integer',
    )
    expect(toUserFacingErrorMessage(validation, 'ai.catalog.validation.saveForm')).toBe('invalid agent model: config.limit.context must be a positive integer')
    expect(toUserFacingErrorMessage(new ApiError('Bad Request', 400, 'validation'), 'ai.catalog.validation.saveForm')).toBe('保存失败，请检查表单后重试')
    expect(toUserFacingErrorMessage(undefined, 'ai.catalog.validation.saveForm')).toBe('保存失败，请检查表单后重试')
    expect(toUserFacingErrorMessage('plain string', 'ai.common.resourceLoadFailed')).toBe('资源加载失败')
    setLocale('en-US')
    expect(toUserFacingErrorMessage(new Error('opaque'), 'ai.common.resourceLoadFailed')).toBe('Failed to load resources')
  })

  // 测试意图：传输层没有 status，用 client 生成的稳定 code 识别，标题文本不参与。
  it('classifies transport failures by code', () => {
    setLocale('zh-CN')
    expect(
      toUserFacingErrorMessage(new ApiError('Failed to fetch', undefined, 'network_error'), 'ai.common.resourceLoadFailed'),
    ).toBe('网络异常，请稍后重试')
    expect(toUserFacingErrorMessage(new ApiError('Request timeout', undefined, 'timeout'), 'ai.common.resourceLoadFailed')).toBe(
      '网络异常，请稍后重试',
    )
  })
})
