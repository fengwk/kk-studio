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

// 按源码顺序识别非代码 token。仅提取字符串/文本块的原文，不求值 Java 表达式。
const javaNonCode = /"""[ \t\f]*(?:\r\n|\r|\n)(?<block>(?:\\[\s\S]|[^\\])*?)"""|"(?<string>(?:\\[^\r\n]|[^"\\\r\n])*)"|'(?:\\[^\r\n]|[^'\\\r\n])*'|\/\/[^\r\n]*|\/\*[\s\S]*?\*\//gu

/** 用等长空白替换 Java 注释与字面量，保留换行和偏移。 */
export function stripJavaCommentsAndLiterals(source) {
  return source.replace(javaNonCode, (token) => token.replace(/[^\r\n]/g, ' '))
}

export function javaStringLiterals(source) {
  const literals = []
  for (const { 0: token, index: start, groups: { block, string } } of source.matchAll(javaNonCode)) {
    const text = block ?? string
    if (text === undefined) {
      continue
    }
    const end = start + token.length
    const contentStart = block === undefined ? start + 1 : end - text.length - 3
    literals.push({ text, line: lineNumberAt(source, contentStart), start, end })
  }
  return literals
}
