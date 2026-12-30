import { describe, expect, it, vi } from 'vitest'
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path, { join } from 'node:path'
import { checkCss, debtCounts, selectorTargets } from './check-css.mjs'

describe('CSS ownership selector targets', () => {
  it('checks only the rightmost target and ignores classes inside :not/:has', () => {
    expect(selectorTargets('.card .button:not(.danger):has(.icon)')).toEqual(['button'])
  })

  it('handles comma-separated target selectors independently', () => {
    expect(selectorTargets('.card:hover, .button:focus-visible')).toEqual(['card', 'button'])
  })

  it('handles nested selector functions without confusing their commas with outer separators', () => {
    expect(selectorTargets('.layout :is(.button:not(:where(.danger, .is-active)), .row .link)')).toEqual(['button', 'link'])
  })
})

it('counts only declarations outside the visual contract', () => {
  expect(debtCounts('src/styles.css', `
    :where(button):focus-visible { outline: 1px solid var(--border); outline-offset: 1px; }
    .ok { padding: 0 1px calc(var(--space-2) - 1px); box-shadow: var(--shadow-md); }
    @media (forced-colors: active) { .ok { color: Highlight !important; } }
    @media (prefers-reduced-motion: reduce) { .ok { animation: none !important; } }
    .bad { padding: calc(var(--space-2) + 2px); gap: 0 var(--control-h); box-shadow: 0 0 2px; }
    .bad { outline-offset: 2px; transition: opacity 120ms, all 200ms; color: inherit !important; }
    @media (forced-colors: active), print { .bad { color: inherit !important; } }
  `)).toEqual({ spacing: 2, 'box-shadow': 1, outline: 1, 'transition-all': 1, important: 2 })
})

it('rejects a removed stylesheet in the baseline until it is pruned', () => {
  const root = mkdtempSync(join(tmpdir(), 'check-css-'))
  try {
    mkdirSync(join(root, 'src'))
    mkdirSync(join(root, 'scripts'))
    writeFileSync(join(root, 'src/styles.css'), ':root { /* @palette:start */ /* @palette:end */ }\n')
    const baseline = join(root, 'scripts/check-css-baseline.json')
    writeFileSync(baseline, '{"src/removed.css":{"spacing":1}}\n')
    expect(checkCss(root)).toEqual([
      'src/removed.css [baseline] stylesheet no longer exists; run check-css.mjs --update-baseline',
    ])
    expect(checkCss(root, { updateBaseline: true })).toEqual([])
    expect(JSON.parse(readFileSync(baseline, 'utf8'))).toEqual({})
    expect(checkCss(root)).toEqual([])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

it('uses slash keys for existing debt and ownership with Windows relative paths', () => {
  const root = mkdtempSync(join(tmpdir(), 'check-css-'))
  const relative = path.win32.relative
  const spy = vi.spyOn(path, 'relative').mockImplementation(relative)
  try {
    mkdirSync(join(root, 'src/shared/ui/controls'), { recursive: true })
    mkdirSync(join(root, 'scripts'))
    writeFileSync(join(root, 'src/styles.css'), ':root { /* @palette:start */ /* @palette:end */ }\n')
    writeFileSync(join(root, 'src/shared/ui/controls/Button.css'), '.button { padding: 3px; }\n')
    const baseline = join(root, 'scripts/check-css-baseline.json')
    expect(checkCss(root, { updateBaseline: true })).toEqual([])
    expect(JSON.parse(readFileSync(baseline, 'utf8'))).toEqual({ 'src/shared/ui/controls/Button.css': { spacing: 1 } })
    expect(checkCss(root)).toEqual([])
    writeFileSync(join(root, 'src/page.css'), '.page .button { padding: 0; }\n')
    expect(checkCss(root)).toEqual(['src/page.css:1 [shared-owner] .button belongs to src/shared/ui/controls/Button.css'])
  } finally {
    spy.mockRestore()
    rmSync(root, { recursive: true, force: true })
  }
})

it.each(['rgb(1 2 3)', 'oklch(60% 0.1 90)'])('allows %s only inside the palette', (color) => {
  const root = mkdtempSync(join(tmpdir(), 'check-css-'))
  try {
    mkdirSync(join(root, 'src'))
    mkdirSync(join(root, 'scripts'))
    writeFileSync(join(root, 'scripts/check-css-baseline.json'), '{}')
    const styles = join(root, 'src/styles.css')
    const declaration = `--palette-accent: ${color};`
    writeFileSync(styles, `:root {\n/* @palette:start */\n${declaration}\n/* @palette:end */\n}\n`)
    expect(checkCss(root)).toEqual([])
    writeFileSync(styles, `:root {\n/* @palette:start */\n/* @palette:end */\n${declaration}\n}\n`)
    expect(checkCss(root)).toEqual([`src/styles.css:4 [raw-color] ${color.split('(')[0]}() is outside the palette layer`])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

it('rejects a new debt file and an override even when a baseline already exists', () => {
  const root = mkdtempSync(join(tmpdir(), 'check-css-'))
  try {
    mkdirSync(join(root, 'src/shared/ui/controls'), { recursive: true })
    mkdirSync(join(root, 'scripts'))
    writeFileSync(join(root, 'src/styles.css'), ':root { /* @palette:start */ /* @palette:end */ }\n')
    writeFileSync(join(root, 'src/shared/ui/controls/Button.css'), '.button { padding: 0; }\n')
    writeFileSync(join(root, 'src/page.css'), '.page .button { padding: 3px; }\n')
    writeFileSync(join(root, 'scripts/check-css-baseline.json'), '{}\n')
    expect(checkCss(root, { updateBaseline: true })).toEqual([
      'src/page.css [spacing] 1 exceeds baseline 0',
      'src/page.css:1 [shared-owner] .button belongs to src/shared/ui/controls/Button.css',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
