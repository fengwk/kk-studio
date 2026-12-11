import type { ReactNode } from 'react'
import { createContext } from 'react'

/** Authorized space Environments are available for historical result resolution; actions are owner-only. */
export interface ToolCapabilityEnvironment {
  environmentId: string
  isOwner: boolean
  action?: ReactNode
}

export const ToolCapabilityUpgradeContext = createContext<ToolCapabilityEnvironment[]>([])
