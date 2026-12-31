import { createContext } from 'react'
import type { QueryClient } from '@tanstack/react-query'

export type AssetKind = 'agents' | 'environments'
export const assetPrefix = (kind: AssetKind) => ['workbench-assets', kind] as const

// Resolve lazily: Space clients are created as directories and panes mount.
export const WorkbenchClients = createContext<(() => QueryClient[]) | null>(null)
