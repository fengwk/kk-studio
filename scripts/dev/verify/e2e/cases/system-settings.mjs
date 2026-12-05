import {
  HttpError,
  assert,
  assertDecimalVersion,
  assertExactFields,
  expectHttpError,
} from '../lib/http.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

const SECTION_NAMES = [
  'tool',
  'aiRuntime',
  'environment',
  'backendNetwork',
  'storageMedia',
  'mux',
  'advanced',
]

function updateBody(settings, expectedVersion = settings.version) {
  return {
    tool: settings.tool,
    aiRuntime: settings.aiRuntime,
    environment: settings.environment,
    backendNetwork: settings.backendNetwork,
    storageMedia: settings.storageMedia,
    mux: settings.mux,
    advanced: settings.advanced,
    expectedVersion,
  }
}

/** Long 字段 wire 形态为十进制字符串：TTL/扫描间隔必须是正整数字符串（非 0，也绝不是 number）。 */
function assertPositiveDecimal(value, label) {
  assert(
    typeof value === 'string' && /^[1-9][0-9]*$/.test(value),
    `${label} must be a positive decimal string: ${JSON.stringify(value)}`,
  )
}

/** 空名单允许禁用 HTTP 重试，非空项必须是互不重复的 400–599 整数。 */
function assertRetryStatusCodes(list, label) {
  assert(
    Array.isArray(list),
    `${label} must be an array: ${JSON.stringify(list)}`,
  )
  assert(new Set(list).size === list.length, `${label} must not contain duplicates`)
  for (const code of list) {
    assert(
      Number.isInteger(code) && code >= 400 && code <= 599,
      `${label} must contain only 400-599 integers: ${JSON.stringify(list)}`,
    )
  }
}

registerCase({
  id: 'settings.system_contract_cas',
  level: 'L1',
  title: 'SystemSettings 完整聚合、严格校验、CAS 与恢复',
  docs:
    'GET 七 section + decimal-string Long/version，mux.stunUrls 为最多 16 个 stun:/stuns: 主机 URI 数组且精确去重保序（空数组允许）；aiRuntime.modelHttpRetryStatusCodes 为 400–599 整数数组，storageMedia 的 tmp TTL/扫描间隔为正整数字符串、imageTier 为 720P/1080P/ORIGINAL、maxImagesPerRequest 为正整数；Composer 图片输入接口只返回有效数量上限（未指定模型时取系统上限）；PUT 全局代理、STUN 列表与重试名单 roundtrip；非法代理/凭据/重试名单形状和缺 backendNetwork 400 fail-closed；mux_static_key 不得出现在 HTTP 设置；严格权限和 CAS；finally 用最新版本恢复原值',
  async run(ctx) {
    const readSettings = async () => {
      const { json } = await ctx.call('GET', '/api/platform/settings')
      return json
    }

    const before = await readSettings()
    for (const section of SECTION_NAMES) {
      assert(before[section] != null, `missing SystemSettings section ${section}`)
    }
    assertDecimalVersion(before.version, 'system settings version')
    assertDecimalVersion(
      before.aiRuntime.retryBaseDelayMillis,
      'aiRuntime.retryBaseDelayMillis',
    )
    assertExactFields(before, [...SECTION_NAMES, 'version', 'createdAt', 'updatedAt'], 'SystemSettings')
    assertExactFields(before.mux, ['stunUrls'], 'SystemSettings.mux')
    assert(
      Array.isArray(before.mux.stunUrls) && before.mux.stunUrls.length <= 16,
      `mux.stunUrls must be an array of at most 16 entries: ${JSON.stringify(before.mux.stunUrls)}`,
    )
    assert(
      before.mux.stunUrls.every((url) => typeof url === 'string'),
      `mux.stunUrls entries must be strings: ${JSON.stringify(before.mux.stunUrls)}`,
    )
    assert(
      new Set(before.mux.stunUrls).size === before.mux.stunUrls.length,
      'mux.stunUrls must contain no exact-string duplicates',
    )
    assert(
      !JSON.stringify(before).includes('mux_static_key'),
      'mux_static_key must never appear in the HTTP settings resource',
    )
    assertExactFields(before.storageMedia, [
      'uploadExpiresSeconds', 's3PresignDefaultExpiresSeconds', 's3PresignMaxExpiresSeconds',
      'canvasMediaProcessTimeoutMillis', 'thumbnailMaxDimension', 'thumbnailQuality',
      'imageTier', 'temporaryResourceTtlSeconds', 'temporaryResourceCleanupIntervalSeconds',
      'maxImagesPerRequest',
    ], 'SystemSettings.storageMedia')
    assert(
      ['720P', '1080P', 'ORIGINAL'].includes(before.storageMedia.imageTier),
      `storageMedia.imageTier has an invalid value: ${JSON.stringify(before.storageMedia.imageTier)}`,
    )
    assert(
      Number.isInteger(before.storageMedia.maxImagesPerRequest)
        && before.storageMedia.maxImagesPerRequest > 0,
      `storageMedia.maxImagesPerRequest must be a positive integer: ${JSON.stringify(before.storageMedia.maxImagesPerRequest)}`,
    )
    const { json: imageInput } = await ctx.call('GET', '/api/platform/settings/image-input')
    assertExactFields(imageInput, ['maxImagesPerRequest'], 'Composer image input settings')
    assert(
      imageInput.maxImagesPerRequest === before.storageMedia.maxImagesPerRequest,
      'Composer must use the system image limit when no model limit is known',
    )
    // 系统默认值必须存在且形状合法：HTTP 重试白名单是 400–599 整数数组，tmp TTL/扫描间隔是正整数字符串。
    assertRetryStatusCodes(
      before.aiRuntime.modelHttpRetryStatusCodes,
      'aiRuntime.modelHttpRetryStatusCodes',
    )
    assertPositiveDecimal(
      before.storageMedia.temporaryResourceTtlSeconds,
      'storageMedia.temporaryResourceTtlSeconds',
    )
    assertPositiveDecimal(
      before.storageMedia.temporaryResourceCleanupIntervalSeconds,
      'storageMedia.temporaryResourceCleanupIntervalSeconds',
    )

    const original = before.aiRuntime.retryBaseDelayMillis
    const changed = original === '2501' ? '2502' : '2501'
    const originalNetwork = structuredClone(before.backendNetwork)
    assert(
      Array.isArray(originalNetwork.allowedPrivateDestinations),
      'backendNetwork.allowedPrivateDestinations must be an array',
    )
    const originalRetryCodes = before.aiRuntime.modelHttpRetryStatusCodes.slice()
    // 选择一份与当前默认不同的合法名单，确保 CAS roundtrip 真正证明持久化。
    const changedRetryCodes = JSON.stringify(originalRetryCodes) === JSON.stringify([429, 503])
      ? [429, 503, 504]
      : [429, 503]
    try {
      const update = updateBody(structuredClone(before))
      update.aiRuntime.retryBaseDelayMillis = changed
      update.aiRuntime.modelHttpRetryStatusCodes = changedRetryCodes
      // 仅保存重启生效配置，不连接代理、不更改运行期客户端。
      update.backendNetwork = {
        ...update.backendNetwork,
        proxyUrl: 'http://proxy.example.test:3128',
        noProxyHosts: '',
      }
      const { json } = await ctx.call('PUT', '/api/platform/settings', update)
      const saved = json
      assertDecimalVersion(saved.version, 'saved system settings version')
      assert(saved.version !== before.version, 'SystemSettings CAS PUT must advance version')
      assert(
        saved.aiRuntime.retryBaseDelayMillis === changed,
        'SystemSettings change was not persisted',
      )
      const reread = await readSettings()
      for (const actual of [saved, reread]) {
        assert(
          actual.backendNetwork.proxyUrl === update.backendNetwork.proxyUrl && actual.backendNetwork.noProxyHosts === '',
          'global backendNetwork proxy did not roundtrip',
        )
        assert(
          JSON.stringify(actual.aiRuntime.modelHttpRetryStatusCodes) ===
            JSON.stringify(changedRetryCodes),
          'aiRuntime.modelHttpRetryStatusCodes did not roundtrip',
        )
        assert(
          JSON.stringify(actual.mux) === JSON.stringify(update.mux),
          'mux.stunUrls did not roundtrip unchanged',
        )
        assert(
          JSON.stringify(actual.backendNetwork.allowedPrivateDestinations) ===
            JSON.stringify(originalNetwork.allowedPrivateDestinations),
          'backendNetwork.allowedPrivateDestinations did not roundtrip unchanged',
        )
      }
      // 非法 URL / 凭据 / 缺 section 都不得推进版本或改变已保存代理。
      for (const proxyUrl of [
        'http://proxy.example.test',
        'https://proxy.example.test:3128',
        'socks5://proxy.example.test:1080',
        'http://synthetic-user:synthetic-password@proxy.example.test:3128',
        'http://proxy.example.test:3128/path',
      ]) {
        const invalid = updateBody(structuredClone(saved))
        invalid.backendNetwork.proxyUrl = proxyUrl
        const error = await expectHttpError(() => ctx.call('PUT', '/api/platform/settings', invalid), {
          status: 400,
          code: 'validation',
        })
        assert(
          !String(error.body).includes('synthetic-user') &&
            !String(error.body).includes('synthetic-password'),
          'backendNetwork validation error must not echo proxy credentials',
        )
      }
      const missingNetwork = updateBody(structuredClone(saved))
      delete missingNetwork.backendNetwork
      await expectHttpError(() => ctx.call('PUT', '/api/platform/settings', missingNetwork), {
        status: 400,
        code: 'validation',
      })
      const afterInvalid = await readSettings()
      assert(
        afterInvalid.version === saved.version &&
          afterInvalid.backendNetwork.proxyUrl === saved.backendNetwork.proxyUrl &&
          afterInvalid.backendNetwork.noProxyHosts === saved.backendNetwork.noProxyHosts &&
          JSON.stringify(afterInvalid.backendNetwork.allowedPrivateDestinations) ===
            JSON.stringify(originalNetwork.allowedPrivateDestinations),
        'invalid backendNetwork update must leave persisted settings unchanged',
      )
      // 重试名单严格整数形状：非数组/小数/字符串/越界/重复/null 元素一律 400，且不推进版本、不改已保存名单。
      for (const invalidList of [
        429,
        '429',
        429.5,
        [429.5],
        ['429'],
        [399],
        [600],
        [429, 429],
        [null],
        {},
      ]) {
        const invalid = updateBody(structuredClone(saved))
        invalid.aiRuntime.modelHttpRetryStatusCodes = invalidList
        await expectHttpError(() => ctx.call('PUT', '/api/platform/settings', invalid), {
          status: 400,
          code: 'validation',
        })
      }
      const afterInvalidRetry = await readSettings()
      assert(
        afterInvalidRetry.version === saved.version &&
          JSON.stringify(afterInvalidRetry.aiRuntime.modelHttpRetryStatusCodes) ===
            JSON.stringify(changedRetryCodes),
        'invalid retry status list must leave persisted settings unchanged',
      )

      const badPermission = updateBody(structuredClone(saved))
      badPermission.tool.permission[' write'] = badPermission.tool.permission['write']
      delete badPermission.tool.permission['write']
      await expectHttpError(() => ctx.call('PUT', '/api/platform/settings', badPermission), {
        status: 400,
        code: 'validation',
      })
      assert(
        (await readSettings()).version === saved.version,
        'validation failure must not advance SystemSettings version',
      )

      await expectHttpError(
        () =>
          ctx.call(
            'PUT',
            '/api/platform/settings',
            updateBody(structuredClone(saved), before.version),
          ),
        { status: 409, code: 'version_conflict' },
      )
      assert(
        (await readSettings()).version === saved.version,
        'CAS conflict must not advance SystemSettings version',
      )
    } finally {
      for (let attempt = 0; attempt < 5; attempt++) {
        const latest = await readSettings()
        if (
          latest.aiRuntime.retryBaseDelayMillis === original &&
          JSON.stringify(latest.aiRuntime.modelHttpRetryStatusCodes) ===
            JSON.stringify(originalRetryCodes) &&
          (latest.backendNetwork.proxyUrl ?? null) === (originalNetwork.proxyUrl ?? null) &&
          latest.backendNetwork.noProxyHosts === originalNetwork.noProxyHosts &&
          JSON.stringify(latest.backendNetwork.allowedPrivateDestinations) ===
            JSON.stringify(originalNetwork.allowedPrivateDestinations)
        ) {
          break
        }
        const restore = updateBody(structuredClone(latest))
        restore.aiRuntime.retryBaseDelayMillis = original
        restore.aiRuntime.modelHttpRetryStatusCodes = originalRetryCodes
        restore.backendNetwork = originalNetwork
        try {
          await ctx.call('PUT', '/api/platform/settings', restore)
          break
        } catch (error) {
          if (!(error instanceof HttpError) || error.status !== 409) {
            throw error
          }
          // 恢复写入只容忍并发推进版本的 CAS 冲突，其它 409 原样失败。
          let problem = null
          try {
            problem = JSON.parse(error.body)
          } catch {
            problem = null
          }
          if (problem?.code !== 'version_conflict') {
            throw error
          }
        }
      }
      const restored = await readSettings()
      assert(
        restored.aiRuntime.retryBaseDelayMillis === original,
        `SystemSettings restore retries exhausted: ${restored.aiRuntime.retryBaseDelayMillis}`,
      )
      assert(
        JSON.stringify(restored.aiRuntime.modelHttpRetryStatusCodes) ===
          JSON.stringify(originalRetryCodes),
        `SystemSettings retry status restore retries exhausted: ${restored.aiRuntime.modelHttpRetryStatusCodes}`,
      )
      assert(
        (restored.backendNetwork.proxyUrl ?? null) === (originalNetwork.proxyUrl ?? null) &&
          restored.backendNetwork.noProxyHosts === originalNetwork.noProxyHosts &&
          JSON.stringify(restored.backendNetwork.allowedPrivateDestinations) ===
            JSON.stringify(originalNetwork.allowedPrivateDestinations),
        'SystemSettings backendNetwork restore retries exhausted',
      )
    }
  },
})
