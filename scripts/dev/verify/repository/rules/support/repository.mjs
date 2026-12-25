import { existsSync, readdirSync } from 'node:fs'
import path from 'node:path'

export function relativeFromRoot(context, absolutePath) {
  return path.relative(context.root, absolutePath).split(path.sep).join('/')
}

export function walkFiles(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const absolutePath = path.join(directory, entry.name)
    return entry.isDirectory() ? walkFiles(absolutePath) : [absolutePath]
  })
}

export function walkDirectories(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (!entry.isDirectory()) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    return [absolutePath, ...walkDirectories(absolutePath)]
  })
}

export function walkRepositoryFiles(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (['.git', '.workspace', 'node_modules', 'target', 'dist', 'coverage', 'reports'].includes(entry.name)) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    return entry.isDirectory() ? walkRepositoryFiles(absolutePath) : [absolutePath]
  })
}

export function lineNumberAt(source, index) {
  return source.slice(0, index).split('\n').length
}

export function fileLines(context, relativePath) {
  return context
    .read(relativePath)
    .split(/\r?\n/u)
    .map((line, index) => ({ line: index + 1, text: line }))
}

export function isWithin(relativePath, root) {
  const normalized = root.endsWith('/') ? root.slice(0, -1) : root
  return relativePath === normalized || relativePath.startsWith(`${normalized}/`)
}
