import path from 'node:path'
import { relativeFromRoot, walkFiles } from './support/repository.mjs'

/** 用等长空白替换 Java 注释与字面量，保留换行以维持行号。 */
function stripJavaCommentsAndLiterals(source) {
  return source.replace(
    /"""(?:\\.|[^\\])*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\/[^\n]*|\/\*[\s\S]*?\*\//gsu,
    (token) => token.replace(/[^\n]/gu, ' '),
  )
}

/** 服务端生产代码禁止 Object.wait/notify/notifyAll；虚拟线程等待统一使用 Condition。 */
export function checkVirtualThreadWaitNotifyBoundary(context) {
  const forbidden = /\b(wait|notifyAll|notify)\s*\(/gu
  const productionJava = walkFiles(path.join(context.root, 'server'))
    .filter((filePath) => filePath.endsWith('.java'))
    .map((filePath) => relativeFromRoot(context, filePath))
    .filter((relativePath) => relativePath.includes('/src/main/java/') && !relativePath.includes('/target/'))
  for (const relativePath of productionJava) {
    const lines = stripJavaCommentsAndLiterals(context.read(relativePath)).split(/\r?\n/u)
    for (let index = 0; index < lines.length; index++) {
      for (const match of lines[index].matchAll(forbidden)) {
        context.addError(
          `${relativePath}:${index + 1}: Object.${match[1]} is forbidden in server production code; use ReentrantLock/Condition`,
        )
      }
    }
  }
}
