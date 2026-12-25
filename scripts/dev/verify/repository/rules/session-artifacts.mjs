import { readdirSync } from 'node:fs'
import path from 'node:path'
import { markdownSurfaces } from './docs.mjs'
import { outsideFencedCode } from './support/markdown.mjs'
import { relativeFromRoot } from './support/repository.mjs'

/** 源码、配置与文档中不得出现会话过程用语；AGENTS.md 是 Agent 工作规则，不在此列。 */
const sessionArtifactTerms = ['本切片', '独立切片', 'this slice', 'Branch B', '/.workspace/']
const sessionArtifactExcludedPaths = new Set([
  'scripts/dev/verify/repository/rules/session-artifacts.mjs',
])
const sessionArtifactExcludedPrefixes = ['scripts/dev/verify/repository/tests/']
const sessionArtifactExtensions = new Set([
  '.java', '.ts', '.tsx', '.js', '.mjs', '.cjs', '.yml', '.yaml', '.properties', '.sql', '.sh', '.ps1', '.txt',
])
const generatedDirectories = new Set(['.git', '.workspace', 'node_modules', 'target', 'dist', 'coverage', 'reports'])

function sourceFiles(directory) {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (generatedDirectories.has(entry.name)) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      return sourceFiles(absolutePath)
    }
    return sessionArtifactExtensions.has(path.extname(entry.name)) ? [absolutePath] : []
  })
}

export function checkNoSessionArtifacts(context) {
  for (const relativePath of markdownSurfaces) {
    const source = outsideFencedCode(context.read(relativePath))
    for (const term of sessionArtifactTerms) {
      if (source.includes(term)) {
        context.addError(`${relativePath}: contains prohibited session artifact '${term}'`)
      }
    }
    if (/workspace\s+notes/iu.test(source)) {
      context.addError(`${relativePath}: contains prohibited session artifact 'Workspace NOTES'`)
    }
  }
  for (const file of sourceFiles(context.root)) {
    const relativePath = relativeFromRoot(context, file)
    if (
      sessionArtifactExcludedPaths.has(relativePath) ||
      sessionArtifactExcludedPrefixes.some((prefix) => relativePath.startsWith(prefix))
    ) {
      continue
    }
    context
      .read(relativePath)
      .split('\n')
      .forEach((line, index) => {
        for (const term of sessionArtifactTerms) {
          if (line.includes(term)) {
            context.addError(`${relativePath}:${index + 1}: contains prohibited session artifact '${term}'`)
          }
        }
      })
  }
}
