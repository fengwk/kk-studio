import path from 'node:path'
import { lineNumberAt, relativeFromRoot, walkRepositoryFiles } from './support/repository.mjs'

function* goImports(source) {
  // Blank comments to keep import offsets aligned with the original file.
  const uncommented = source.replace(/\/\/[^\r\n]*|\/\*[\s\S]*?\*\//g, (comment) => comment.replace(/[^\r\n]/g, ' '))
  const declaration = uncommented.search(/(?:^|;)[ \t]*(?:func|type|var|const)\b/m)
  const preamble = declaration < 0 ? uncommented : uncommented.slice(0, declaration)
  const imports = /(?:^|;)[ \t]*import\b[ \t]*(?:\([^)]*\)|(?:(?:[\p{L}_][\p{L}\p{Nd}_]*|\.)[ \t]*)?"[^"\r\n]+")/gmu
  for (const statement of preamble.matchAll(imports)) {
    for (const literal of statement[0].matchAll(/"([^"\r\n]+)"/g)) {
      yield { imported: literal[1], line: lineNumberAt(source, statement.index + literal.index) }
    }
  }
}

export function checkEnvironmentLayering(context) {
  const layerByPackage = new Map([
    [1, ['mux', 'native', 'executionipc', 'toolcli', 'textcodec', 'uuid', 'skillset', 'id']],
    [2, ['capability', 'runtime', 'localagent', 'temp', 'update', 'card', 'config', 'protocol', 'skillstore', 'workspace']],
    [3, ['transport', 'ide', 'coding', 'lsp', 'hostmcp']],
  ].flatMap(([layer, packages]) => packages.map((name) => [name, layer])))
  const files = walkRepositoryFiles(path.join(context.root, 'environment'))
    .filter((file) => file.endsWith('.go') && !file.endsWith('_test.go'))
  if (files.length === 0) {
    return
  }
  const modulePath = context.read('environment/go.mod').match(/^\s*module[ \t]+(?:"([^"\n]+)"|([^\s"]+))/m)
  if (!modulePath) {
    context.addError('environment/go.mod: Environment Go layering requires a module path')
    return
  }
  const importPrefix = `${modulePath[1] ?? modulePath[2]}/internal/`
  for (const absolutePath of files) {
    const file = relativeFromRoot(context, absolutePath)
    const sourcePackage = file.match(/^environment\/internal\/([^/]+)\//)?.[1]
    const sourceLayer = file.startsWith('environment/cmd/kk-cli/') ? 4 : layerByPackage.get(sourcePackage)
    if (sourcePackage && !sourceLayer) {
      context.addError(`${file}: Environment Go layering: unregistered internal package ${sourcePackage}; update the layer map and docs/environment/README.md`)
    }
    for (const { imported, line } of goImports(context.read(file))) {
      if (!imported.startsWith(importPrefix)) {
        continue
      }
      const targetPackage = imported.slice(importPrefix.length).split('/', 1)[0]
      const targetLayer = layerByPackage.get(targetPackage)
      const location = `${file}:${line}: Environment Go layering`
      if (!targetLayer) {
        context.addError(`${location}: unregistered internal import ${imported}; update the layer map and docs/environment/README.md`)
      } else if (!sourceLayer && !sourcePackage) {
        context.addError(`${location}: unregistered source package must not import ${imported}`)
      } else if (sourceLayer === 1) {
        // The standalone interoperability test peer is not part of the Mux library.
        if (path.posix.dirname(file) !== 'environment/internal/mux/cmd/mux-interop' || imported !== `${importPrefix}mux`) {
          context.addError(`${location}: L1 (${sourcePackage}) must not import internal package ${imported}`)
        }
      } else if (targetLayer > sourceLayer) {
        context.addError(`${location}: L${sourceLayer} (${sourcePackage}) must not import L${targetLayer} (${targetPackage}): ${imported}`)
      }
    }
  }
}
