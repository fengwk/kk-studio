import assert from 'node:assert/strict'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

/** 本地引用必须存在，action 元数据同样扫描。 */
const LOCAL_REFERENCE = /^\.\/\.github\/(?:workflows\/[A-Za-z0-9._-]+\.ya?ml|actions\/[A-Za-z0-9._/-]+)$/u

function actionMetadata(directory) {
  if (!existsSync(directory)) return []
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name)
    if (entry.isDirectory()) return actionMetadata(full)
    return entry.isFile() && /^action\.ya?ml$/u.test(entry.name) ? [full] : []
  })
}

/**
 * 第三方 GitHub Action 的唯一事实源：每个 major tag 固定到它当前解析出的完整 commit SHA，
 * 并保留 `# vN` 说明。SHA 由 `git ls-remote https://github.com/<owner>/<repo> refs/tags/vN`
 * 逐项验证后记录在这里；升级只允许同步 SHA/注释，不允许退回可变 tag。
 */
const PINNED_ACTIONS = new Map([
  ['actions/checkout', { sha: '11d5960a326750d5838078e36cf38b85af677262', version: 'v4' }],
  ['actions/setup-java', { sha: 'cf277c60eb25467037889841efdb72551f06f6c3', version: 'v4' }],
  ['actions/setup-node', { sha: '49933ea5288caeca8642d1e84afbd3f7d6820020', version: 'v4' }],
  ['actions/setup-go', { sha: 'b7ad1dad31e06c5925ef5d2fc7ad053ef454303e', version: 'v7.0.0' }],
  ['actions/upload-artifact', { sha: 'ea165f8d65b6e75b540449e92b4886f43607fa02', version: 'v4' }],
  ['actions/download-artifact', { sha: 'd3f86a106a0bac45b974a628896c90dbdf5c8093', version: 'v4' }],
  ['actions/cache', { sha: '0057852bfaa89a56745cba8c7296529d2fc39830', version: 'v4' }],
  ['actions/cache/restore', { sha: '0057852bfaa89a56745cba8c7296529d2fc39830', version: 'v4' }],
  ['docker/setup-buildx-action', { sha: '8d2750c68a42422c14e847fe6c8ac0403b4cbd6f', version: 'v3' }],
  ['docker/login-action', { sha: 'c94ce9fb468520275223c153574b00df6fe4bcc9', version: 'v3' }],
  ['docker/build-push-action', { sha: '10e90e3645eae34f1e60eeb005ba3a3d33f178e8', version: 'v6' }],
])

const USES_STEP = /^\s+(?:-\s+)?uses:/gm
const USES_REFERENCE = /^\s+(?:-\s+)?uses:\s*(\S+)(?:\s+#\s*(\S+))?\s*$/gm

function assertActionPins(root) {
  // 逐行扫描全部工作流：tag/branch 引用、缺失 `# vN` 说明、或未登记的 action 都会失败，
  // 避免 CI 静默执行可变代码。
  let pinnedCount = 0
  const workflows = path.join(root, '.github/workflows')
  const files = [
    ...readdirSync(workflows, { withFileTypes: true })
      .filter((entry) => entry.isFile() && /\.ya?ml$/u.test(entry.name))
      .map((entry) => path.join(workflows, entry.name)),
    ...actionMetadata(path.join(root, '.github/actions')),
  ]
  for (const file of files) {
    const relativePath = path.relative(root, file)
    const source = readFileSync(file, 'utf8')

    const stepCount = [...source.matchAll(USES_STEP)].length
    const references = [...source.matchAll(USES_REFERENCE)]
    assert.equal(
      references.length,
      stepCount,
      `${relativePath}: every uses: step must use "<owner>/<repo>@<sha> # vN" exactly`,
    )

    for (const [, reference, versionComment] of references) {
      if (LOCAL_REFERENCE.test(reference) && !reference.split('/').includes('..')) {
        const target = path.join(root, reference)
        assert.ok(reference.startsWith('./.github/workflows/')
          ? existsSync(target)
          : ['action.yml', 'action.yaml'].some((name) => existsSync(path.join(target, name))),
        `${relativePath}: missing local reference ${reference}`)
        continue
      }
      const separator = reference.lastIndexOf('@')
      assert.ok(separator > 0, `${relativePath}: ${reference} must be <owner>/<repo>@<ref>`)
      const action = reference.slice(0, separator)
      const revision = reference.slice(separator + 1)

      const expected = PINNED_ACTIONS.get(action)
      assert.ok(expected, `${relativePath}: ${action} is not an approved third-party action`)
      assert.match(
        revision,
        /^[0-9a-f]{40}$/u,
        `${relativePath}: ${action} must pin a full 40-char commit SHA, got ${revision}`,
      )
      assert.equal(
        revision,
        expected.sha,
        `${relativePath}: ${action} drifted from the verified commit SHA`,
      )
      assert.equal(
        versionComment,
        expected.version,
        `${relativePath}: ${action} must keep the "${expected.version}" comment`,
      )
      pinnedCount += 1
    }
  }

  // 防止 `uses:` 被整体移走后守卫静默通过。
  assert.ok(pinnedCount > 0, 'at least one pinned action reference must be present')
}

test('every third-party GitHub Action is pinned to a verified commit SHA', () => {
  assertActionPins(repositoryRoot())
})

for (const extension of ['yml', 'yaml']) {
  test(`checks newly added .${extension} workflows`, (t) => {
    const root = mkdtempSync(path.join(tmpdir(), 'kk-workflow-pins-'))
    t.after(() => rmSync(root, { recursive: true, force: true }))
    const directory = path.join(root, '.github/workflows')
    mkdirSync(directory, { recursive: true })

    const { sha, version } = PINNED_ACTIONS.get('actions/checkout')
    const pinned = `    - uses: actions/checkout@${sha} # ${version}\n`
    writeFileSync(path.join(directory, 'daemon-ci.yml'), pinned)
    writeFileSync(path.join(directory, 'daemon-release.yml'), 'jobs: {}\n')
    writeFileSync(path.join(directory, 'docker-publish.yml'), 'jobs: {}\n')

    // A valid existing pin must not hide an unpinned reference in a new file.
    const file = path.join(directory, `added.${extension}`)
    const unpinned = `    - uses: actions/checkout@${version}\n`
    writeFileSync(file, unpinned)
    assert.throws(() => assertActionPins(root), {
      message: new RegExp(`added\\.${extension}: actions/checkout must pin a full 40-char commit SHA`),
    })
    writeFileSync(file, pinned)
    // Only top-level regular YAML files are workflows.
    const nested = path.join(directory, `nested.${extension}`)
    mkdirSync(nested)
    writeFileSync(path.join(nested, `ignored.${extension}`), unpinned)
    writeFileSync(path.join(directory, 'ignored.txt'), unpinned)
    assertActionPins(root)
  })
}
