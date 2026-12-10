import { createContext, useContext } from 'react'
import type { CatalogPageController } from '@/features/catalog/useCatalogPageController'

export const CatalogRuntimeContext =
  createContext<CatalogPageController | null>(null)

/** 供全局 extension dialog contribution 读取当前 Catalog 页面状态。 */
export function useOptionalCatalogRuntime() {
  return useContext(CatalogRuntimeContext)
}
