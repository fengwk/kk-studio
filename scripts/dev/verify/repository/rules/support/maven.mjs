import { existsSync, statSync } from 'node:fs'
import path from 'node:path'

export const internalMavenGroup = 'fun.fengwk.kk-studio'

const pomCache = new WeakMap()

// 静态读取 POM 的元素路径，只检查项目声明（含所有 profile），不计算 Maven effective model。
function readPom(context, pomPath) {
  if (!pomCache.has(context)) {
    pomCache.set(context, new Map())
  }
  const cache = pomCache.get(context)
  if (cache.has(pomPath)) {
    return cache.get(pomPath)
  }
  const root = { children: [], text: '' }
  const stack = [root]
  const tokens = /<!--[\s\S]*?-->|<\?[\s\S]*?\?>|<!\[CDATA\[([\s\S]*?)\]\]>|<(\/)?([\w.-]+:)?([\w.-]+)(?:\s+[^<>]*?)?\s*(\/?)>|([^<]+)/gu
  for (const [, cdata, closing, , name, empty, text] of context.read(pomPath).matchAll(tokens)) {
    const current = stack.at(-1)
    if (cdata !== undefined || text !== undefined) {
      current.text += cdata ?? text
    } else if (closing) {
      if (current.name !== name) {
        context.addError(`${pomPath}: malformed POM elements`)
        break
      }
      stack.pop()
    } else if (name) {
      const node = { name, children: [], text: '' }
      current.children.push(node)
      if (!empty) {
        stack.push(node)
      }
    }
  }
  const project = root.children.find((node) => node.name === 'project')
  if (stack.length !== 1 || !project) {
    context.addError(`${pomPath}: expected a complete Maven project`)
  }
  const model = { project, parent: children(project, 'parent')[0] }
  cache.set(pomPath, model)
  return model
}

const children = (node, name) => node?.children.filter((child) => child.name === name) ?? []
const value = (node, name) => children(node, name)[0]?.text.trim()

function pomDeclarations(context, pomPath, project, profiled) {
  const containers = profiled
    ? children(project, 'profiles').flatMap((node) => children(node, 'profile'))
    : [project]
  return containers.flatMap((node) => children(node, 'dependencies')).flatMap((node) =>
    children(node, 'dependency').flatMap((dependency) => {
      const groupId = value(dependency, 'groupId')
      const artifactId = value(dependency, 'artifactId')
      const scope = value(dependency, 'scope') ?? 'compile'
      if (
        !groupId || /[$&]/u.test(groupId) ||
        (groupId === internalMavenGroup && (!artifactId || /[$&]/u.test(artifactId + scope)))
      ) {
        context.addError(`${pomPath}: dependency boundary requires literal groupId and literal internal artifactId and scope`)
        return []
      }
      return [{ groupId, artifactId, scope, pomPath, profiled }]
    }),
  )
}

/** Follow the declared local parent, not the directory/aggregation hierarchy. */
export function pomDependencies(context, pomPath) {
  const dependencies = []
  const visited = new Set()
  while (pomPath) {
    if (visited.has(pomPath)) {
      context.addError(`${pomPath}: cyclic Maven parent chain`)
      break
    }
    visited.add(pomPath)
    const model = readPom(context, pomPath)
    model.dependencies ??= [
      ...pomDeclarations(context, pomPath, model.project, false),
      ...pomDeclarations(context, pomPath, model.project, true),
    ]
    dependencies.push(...model.dependencies)

    const { parent } = model
    if (!parent) {
      break
    }
    const parentGroup = value(parent, 'groupId')
    if (!parentGroup || /[$&]/u.test(parentGroup)) {
      context.addError(`${pomPath}: Maven parent groupId must be literal`)
      break
    }
    const relativePath = value(parent, 'relativePath') ?? '../pom.xml'
    let parentPath = path.posix.join(path.posix.dirname(pomPath), relativePath)
    if (relativePath && !path.isAbsolute(relativePath) && parentPath.startsWith('server/')) {
      const absoluteParent = path.join(context.root, parentPath)
      if (existsSync(absoluteParent) && statSync(absoluteParent).isDirectory()) {
        parentPath = `${parentPath}/pom.xml`
      }
      if (existsSync(path.join(context.root, parentPath))) {
        const { project: candidate, parent: ancestor } = readPom(context, parentPath)
        if (
          candidate &&
          value(candidate, 'artifactId') === value(parent, 'artifactId') &&
          (value(candidate, 'groupId') ?? value(ancestor, 'groupId')) === parentGroup &&
          (value(candidate, 'version') ?? value(ancestor, 'version')) === value(parent, 'version')
        ) {
          pomPath = parentPath
          continue
        }
      }
    }
    if (parentGroup === internalMavenGroup) {
      context.addError(`${pomPath}: internal Maven parent must resolve to a matching local server POM`)
    }
    break
  }
  return dependencies
}
