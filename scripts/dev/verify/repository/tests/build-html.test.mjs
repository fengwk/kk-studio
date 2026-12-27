import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const script = path.join(repositoryRoot(), 'scripts/dev/docs/build-html.mjs')

function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-html-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const write = (file, text) => {
    mkdirSync(path.dirname(path.join(root, file)), { recursive: true })
    writeFileSync(path.join(root, file), text)
  }
  // 模拟 htmlview 的同目录构建：保留相对链接，移除标题编号并生成独立 id。
  write('htmlview.mjs', String.raw`
    import assert from 'node:assert/strict'
    import { readFileSync, writeFileSync } from 'node:fs'
    import path from 'node:path'
    const source = process.argv[4]
    const out = process.argv[6]
    assert.equal(path.dirname(source), path.dirname(out))
    const md = readFileSync(source, 'utf8')
    assert.doesNotMatch(md, /^# comment/m)
    writeFileSync(out, md.replace(/^# (.+)$/gm, '<h1>$1</h1>')
      .replace(/^### 1\.1 (.+)$/gm, '<h3 id="sec-1-1">$1</h3>')
      .replace(/\[([^\]]+)\]\(([^)]+)\)/g, '<a href="$2">$1</a>'))
  `)
  write('docs/nested/page.md', '# 子页\n### 1.1 space — 查看目录\n[本页](#11-space--查看目录)')
  const build = (...args) => spawnSync(process.execPath, [script, '--htmlview', 'htmlview.mjs', '--no-install', ...args], {
    cwd: root,
    env: { ...process.env, KK_STUDIO_REPO_ROOT: root },
    encoding: 'utf8',
  })
  return { write, build, read: (file) => readFileSync(path.join(root, file), 'utf8') }
}

test('incremental builds resolve from Markdown, then link to an existing numbered HTML heading', (t) => {
  const { write, read, build } = fixture(t)
  write('src/a b.js', '')
  write('docs/system-design.md', [
    '# 首页', '```sh', '# comment', '```',
    '[目录](../src/) [文件](../src/a%20b.js)',
    '[子页](nested/page.md#11-space--查看目录) [外链](https://example.org/)',
  ].join('\n'))
  const run = (target) => {
    const result = build('--out', 'custom', target)
    assert.equal(result.status, 0, result.stderr)
  }
  run('docs/system-design.md')
  const html = read('custom/system-design.html')
  assert.match(html, /# comment/u)
  assert.ok(html.includes('href="../src/a%20b.js"'))
  assert.ok(html.includes('href="../src/"'))
  assert.ok(decodeURI(html).includes('../docs/nested/page.md#11-space--查看目录'))
  run('docs/nested/page.md')
  assert.ok(read('custom/nested/page.html').includes('href="#sec-1-1"'))
  run('docs/system-design.md')
  const rebuilt = read('custom/system-design.html')
  assert.ok(rebuilt.includes('<a target="_self" href="nested/page.html#sec-1-1">'))
  assert.ok(rebuilt.includes('<a href="https://example.org/">'))
})

test('default build rejects missing files, broken fragments and pages reachable only through source files', (t) => {
  const { write, build } = fixture(t)
  write('README.md', '[独立页](docs/orphan.md)')
  write('docs/orphan.md', '# 独立页')
  write('docs/README.md', '# 文档入口\n[技术](system-design.md)')
  write('docs/system-design.md', '# 首页\n[源码](../README.md) [文件](missing.js) [本页](#oops) [子页](nested/page.md#wrong)')
  const result = build()
  assert.equal(result.status, 1)
  assert.match(result.stderr, /system-design\.html -> .*missing\.js/u)
  assert.match(result.stderr, /system-design\.html -> #oops/u)
  assert.match(result.stderr, /system-design\.html -> nested\/page\.html#wrong/u)
  assert.match(result.stderr, /README\.html -> .*orphan\.html: unreachable/u)
})
