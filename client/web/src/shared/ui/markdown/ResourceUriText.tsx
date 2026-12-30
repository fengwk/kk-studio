import type { ReactNode } from 'react'
import { ResourceUri } from '@/shared/ui/markdown/ResourceUri'

const RESOURCE_URI = /resource:\/\/files\/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?![\w/?#-])/g

/** Renders inline resource references in tool text without treating them as browser URLs. */
export function ResourceUriText({ text }: { text: string }) {
  const parts: ReactNode[] = []
  let offset = 0
  for (const match of text.matchAll(RESOURCE_URI)) {
    const uri = match[0]
    const index = match.index
    parts.push(text.slice(offset, index))
    parts.push(<ResourceUri key={index} uri={uri} />)
    offset = index + uri.length
  }
  parts.push(text.slice(offset))
  return <>{parts}</>
}
