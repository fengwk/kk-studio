import path from 'node:path'
import { lineNumberAt, relativeFromRoot, walkFiles } from './repository.mjs'

export function mainJavaFiles(context, roots = ['server']) {
  return roots.flatMap((root) =>
    walkFiles(path.join(context.root, root))
      .filter((filePath) => filePath.endsWith('.java'))
      .map((filePath) => relativeFromRoot(context, filePath))
      .filter((relativePath) => relativePath.includes('/src/main/java/')),
  )
}

export function javaImportsForFile(context, relativePath) {
  const source = context.read(relativePath)
  return [...source.matchAll(/^\s*import\s+(?:static\s+)?([\w.*]+)\s*;/gmu)].map((match) => ({
    file: relativePath,
    imported: match[1],
    line: lineNumberAt(source, match.index),
  }))
}

export function javaImports(context, directory) {
  return walkFiles(directory)
    .filter((filePath) => filePath.endsWith('.java'))
    .flatMap((filePath) => javaImportsForFile(context, relativeFromRoot(context, filePath)))
}

/** 用等长空白替换 Java 注释与字面量，保留换行以维持行号。 */
export function stripJavaCommentsAndLiterals(source) {
  return source.replace(
    /"""(?:\\.|[^\\])*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\/[^\n]*|\/\*[\s\S]*?\*\//gsu,
    (token) => token.replace(/[^\n]/gu, ' '),
  )
}

export function javaStringLiterals(source) {
  const literals = []
  let index = 0
  while (index < source.length) {
    if (source.startsWith('"""', index)) {
      const end = source.indexOf('"""', index + 3)
      if (end < 0) {
        break
      }
      let contentStart = index + 3
      if (source[contentStart] === '\r') {
        contentStart++
      }
      if (source[contentStart] === '\n') {
        contentStart++
      }
      literals.push({
        text: source.slice(contentStart, end),
        line: lineNumberAt(source, contentStart),
        start: index,
        end: end + 3,
      })
      index = end + 3
    } else if (source[index] === '"') {
      let cursor = index + 1
      while (cursor < source.length && source[cursor] !== '"') {
        if (source[cursor] === '\\') {
          cursor++
        }
        cursor++
      }
      literals.push({
        text: source.slice(index + 1, cursor),
        line: lineNumberAt(source, index),
        start: index,
        end: cursor + 1,
      })
      index = cursor + 1
    } else {
      index++
    }
  }
  return literals
}
