import { createContext, type ReactNode } from 'react'

export interface SystemSectionProps { sessionId: string; entryId: string; name: string; label: string; bytes: number }
export const SystemSectionContext = createContext<((props: SystemSectionProps) => ReactNode) | null>(null)
