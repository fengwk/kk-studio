import type { ReactNode } from 'react'
import { createContext } from 'react'

/** Product-specific recovery UI is injected only for a verified owner/ready Environment. */
export interface ToolCapabilityUpgrade {
  environmentId: string
  action: ReactNode
}

export const ToolCapabilityUpgradeContext = createContext<ToolCapabilityUpgrade | null>(null)
