export function pomDependencies(context, pomRelativePath) {
  const source = context.read(pomRelativePath).replace(/<!--[\s\S]*?-->/gu, '')
  const block = source.match(/<dependencies>([\s\S]*?)<\/dependencies>/u)
  if (!block) {
    return []
  }
  return [...block[1].matchAll(/<dependency>([\s\S]*?)<\/dependency>/gu)].map((match) => {
    const tag = (name) => match[1].match(new RegExp(`<${name}>\\s*([^<\\s]+)\\s*</${name}>`, 'u'))?.[1]
    return {
      groupId: tag('groupId'),
      artifactId: tag('artifactId'),
      scope: tag('scope') ?? 'compile',
    }
  })
}
