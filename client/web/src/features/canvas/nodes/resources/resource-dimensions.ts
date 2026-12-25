import type { Resource } from '@/features/canvas/domain'
import { isFiniteNumber } from '@/shared/lib/value'

/** 资源声明的宽高仅在两者都是有限正数时用于渲染尺寸。 */
export function resourceDimensions(resource: Resource): { width: number; height: number } | null {
  const { width, height } = resource
  return isFiniteNumber(width) && width > 0 && isFiniteNumber(height) && height > 0
    ? { width, height }
    : null
}
