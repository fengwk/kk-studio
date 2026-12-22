import { createContext } from 'react'

export const ToolWorkdirContext = createContext<string | undefined>(undefined)

/** Display only: never resolve or rewrite the underlying tool arguments. */
export function displayPath(path: string, cwd?: string): string {
  if (!cwd) return path
  const windows = /^(?:[a-z]:[\\/]|[\\/]{2}[^\\/])/.test(path.toLowerCase())
  if (!windows && (!path.startsWith('/') || !cwd.startsWith('/'))) return path
  if (windows !== /^(?:[a-z]:[\\/]|[\\/]{2}[^\\/])/.test(cwd.toLowerCase())) return path
  const split = (value: string) => (windows ? value.replaceAll('\\', '/') : value).split('/').filter(Boolean)
  const parts = split(path)
  const base = split(cwd)
  if (parts.includes('..') || base.includes('..')) return path
  if (base.length > parts.length || !base.every((part, index) => windows
    ? part.toLowerCase() === parts[index].toLowerCase() : part === parts[index])) return path
  return parts.slice(base.length).join('/') || '.'
}
