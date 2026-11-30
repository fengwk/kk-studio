import { afterEach, describe, expect, it, vi } from 'vitest'
import { computeScaledDimensions, scaleImageFile } from './image-scaler'

describe('computeScaledDimensions', () => {
  it('fits landscape, portrait, and square images within the selected tier', () => {
    expect(computeScaledDimensions(2000, 1000, '720P')).toEqual({ width: 1280, height: 640 })
    expect(computeScaledDimensions(1000, 2000, '720P')).toEqual({ width: 640, height: 1280 })
    expect(computeScaledDimensions(2000, 2000, '720P')).toEqual({ width: 720, height: 720 })
    expect(computeScaledDimensions(4000, 2000, '1080P')).toEqual({ width: 1920, height: 960 })
  })

  it('keeps in-box images and ORIGINAL unchanged and never upscales', () => {
    expect(computeScaledDimensions(1280, 720, '720P')).toEqual({ width: 1280, height: 720 })
    expect(computeScaledDimensions(300, 200, '1080P')).toEqual({ width: 300, height: 200 })
    expect(computeScaledDimensions(4000, 3000, 'ORIGINAL')).toEqual({ width: 4000, height: 3000 })
  })

  it('enforces the backend decoded pixel budget', () => {
    expect(() => computeScaledDimensions(8000, 5001, 'ORIGINAL')).toThrow(
      'image of 8000x5001 pixels exceeds the decodable pixel budget 40000000',
    )
  })
})

describe('scaleImageFile', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('keeps animated GIF bytes at ORIGINAL and rejects a tier that would discard frames', async () => {
    // 用两个帧走真实动画检测，只替代 jsdom 不支持的浏览器解码。
    const frame = [0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 0x01, 0]
    const bytes = Uint8Array.of(
      0x47, 0x49, 0x46, 0x38, 0x39, 0x61, // GIF89a
      0xd0, 0x07, 0xe8, 0x03, 0x80, 0, 0, // 2000×1000 logical screen
      0, 0, 0, 255, 255, 255, // global color table
      ...frame, ...frame, 0x3b,
    )
    const file = new File([bytes], 'animated.gif', { type: 'image/gif' })
    const close = vi.fn()
    vi.stubGlobal('createImageBitmap', vi.fn(async () => ({ width: 2000, height: 1000, close })))

    const original = await scaleImageFile(file, 'ORIGINAL')
    expect(original.file).toBe(file)
    expect(original).toEqual({
      file,
      originalWidth: 2000,
      originalHeight: 1000,
      storedWidth: 2000,
      storedHeight: 1000,
    })
    await expect(scaleImageFile(file, '720P')).rejects.toThrow('multi-frame image must not be resized to 720P')
    expect(close).toHaveBeenCalledTimes(2)
  })
})
