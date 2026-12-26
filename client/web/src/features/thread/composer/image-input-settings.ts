import { request } from '@/shared/api/client'

/** 读取系统级单次请求图片数量上限，供图片数量提示使用。 */
export function loadImageInputSettings() {
  return request('GET /api/platform/settings/image-input', {})
}
