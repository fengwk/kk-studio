import { createContext } from 'react'

/** durable RESOURCE 的渲染期解析结果（preview 可为 null 表示预览端点不可用）。 */
export interface ResourceBlobUrls {
  /** download-url：下载/原图。 */
  original: string
  /** preview-url：image/video 内联预览。 */
  preview: string | null
  /** storage_blob 的权威媒体类型；不从文件名或 URL 猜测。 */
  mediaType: string
}

/**
 * durable RESOURCE blob URL 的渲染期解析回调；由面板外部的适配层
 * （{@link ThreadPane}）注入 shared storage service，panel 本身保持 API 无关。
 * 原件解析失败时 reject，由消费方显示不可用提示。
 */
export const ResourceBlobUrlContext = createContext<
  ((fileToken: string, options: { signal: AbortSignal }) => Promise<ResourceBlobUrls>) | null
>(null)
