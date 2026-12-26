import { render } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  hasBlockingModal,
  shouldDeferToBlockingModal,
} from '@/shared/ui/blocking-overlay'

describe('keyboard priority guards', () => {
  it('detects Modal/alertdialog/lightbox blocking overlays', () => {
    render(<div className="modal-backdrop" data-testid="modal" />)
    expect(hasBlockingModal()).toBe(true)

    document.body.innerHTML = '<div role="alertdialog"></div>'
    expect(hasBlockingModal()).toBe(true)

    document.body.innerHTML = '<div aria-modal="true"></div>'
    expect(hasBlockingModal()).toBe(true)

    // 图片/视频 Lightbox 同样基于共享 Dialog：以 modal-backdrop + aria-modal 生效。
    document.body.innerHTML =
      '<div class="modal-backdrop"><div role="dialog" aria-modal="true" class="modal-card media-lightbox-card"></div></div>'
    expect(hasBlockingModal()).toBe(true)

    document.body.innerHTML = '<div class="plain-panel"></div>'
    expect(hasBlockingModal()).toBe(false)

    document.body.innerHTML = ''
  })

  it('keeps panel handlers inside the overlay allowed', () => {
    document.body.innerHTML = '<div class="modal-backdrop"><section id="inside"></section></div><section id="outside"></section>'
    const inside = document.getElementById('inside')!
    const outside = document.getElementById('outside')!
    expect(shouldDeferToBlockingModal(inside)).toBe(false)
    expect(shouldDeferToBlockingModal(outside)).toBe(true)
    expect(shouldDeferToBlockingModal(null)).toBe(true)
    document.body.innerHTML = ''
  })
})
