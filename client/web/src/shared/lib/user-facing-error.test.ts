import { describe, expect, it } from 'vitest'
import { ApiError } from '@/shared/api/client'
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
    expect(toUserFacingErrorMessage(error)).toBe(zh)
    setLocale('en-US')
    expect(toUserFacingErrorMessage(error)).toBe(en)
  })

  // 测试意图：只有后端实际报告的 Agent 配置重复错误才显示冲突文案；技能格式和缺失错误各自给出本地化验证提示。
  it.each([
    [
      'agent config skills must not contain duplicates: java',
      '技能名称冲突，请检查勾选项',
      'Skill names conflict. Check the selected items.',
    ],
    [
      'agent config tools must not contain duplicates: search',
      '工具名称冲突，请检查勾选项',
      'Tool names conflict. Check the selected items.',
    ],
    [
      'agent config skills must contain canonical names: Review_Skill',
      '技能名称须为 1–128 个字符，且不能包含控制字符或换行。',
      'Agent skill names must be 1–128 characters without control characters.',
    ],
    ['agent config skills is required', '请填写技能列表', 'The skill list is required.'],
  ])('localizes Agent config validation detail: %s', (detail, zh, en) => {
    const error = new ApiError('Unprocessable Entity', 422, 'validation', undefined, undefined, detail)
    setLocale('zh-CN')
    expect(toUserFacingErrorMessage(error)).toBe(zh)
    setLocale('en-US')
    expect(toUserFacingErrorMessage(error)).toBe(en)
  })

  // 测试意图：提及 skills/tools 本身不能误判为重复配置。
  it('does not classify non-duplicate skill or tool errors as conflicts', () => {
    setLocale('zh-CN')
    expect(toUserFacingErrorMessage(new Error('skills are unavailable'))).toBe(
      '保存失败，请检查必填项后重试',
    )
    expect(toUserFacingErrorMessage(new Error('unknown agent tool: search'))).toBe(
      'unknown agent tool: search',
    )
  })

  // 测试意图：字段校验失败没有状态码分类，改用后端去敏 detail 命中字段文案。
  it('uses the sanitized detail of a validation failure for field wording', () => {
    const validation = new ApiError(
      'Unprocessable Entity',
      422,
      'validation',
      undefined,
      undefined,
      'config.limit.context must be a positive integer',
    )
    setLocale('zh-CN')
    expect(toUserFacingErrorMessage(validation)).toBe('请填写有效的上下文窗口，必须为正整数')
    setLocale('en-US')
    expect(toUserFacingErrorMessage(validation)).toBe(
      'Enter a valid context window; it must be a positive integer',
    )
  })

  // 测试意图：传输层没有 status，用 client 生成的稳定 code 识别，标题文本不参与。
  it('classifies transport failures by code', () => {
    expect(
      toUserFacingErrorMessage(new ApiError('Failed to fetch', undefined, 'network_error')),
    ).toBe('网络异常，请稍后重试')
    expect(toUserFacingErrorMessage(new ApiError('Request timeout', undefined, 'timeout'))).toBe(
      '网络异常，请稍后重试',
    )
  })
})
