const MAX_DECODED_PIXELS = 40_000_000

/** 原文件字节对应的图片事实：四个尺寸相同，因为这里不缩放。 */
export interface OriginalImageMetadata {
  originalWidth: number
  originalHeight: number
  storedWidth: number
  storedHeight: number
}

/**
 * 用浏览器解码读取原始图片的像素尺寸。
 * 解码失败或超出可解码像素上限时抛错，调用方不得继续 reserve。
 */
export async function readOriginalImageMetadata(file: File): Promise<OriginalImageMetadata> {
  if (!file.type.startsWith('image/') || file.type === 'image/') {
    throw new Error(`unsupported image media type: ${file.type || 'unknown'}`)
  }
  const bitmap = await createImageBitmap(file)
  try {
    const { width, height } = bitmap
    if (!Number.isInteger(width) || !Number.isInteger(height) || width <= 0 || height <= 0) {
      throw new Error('Image dimensions must be positive integers')
    }
    if (width * height > MAX_DECODED_PIXELS) {
      throw new Error(`image of ${width}x${height} pixels exceeds the decodable pixel budget ${MAX_DECODED_PIXELS}`)
    }
    return {
      originalWidth: width,
      originalHeight: height,
      storedWidth: width,
      storedHeight: height,
    }
  } finally {
    bitmap.close()
  }
}
