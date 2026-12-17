import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const frontendDir = path.dirname(fileURLToPath(import.meta.url))
const frontendPackage = JSON.parse(readFileSync(path.resolve(frontendDir, '../package.json'), 'utf8'))
const rootPom = readFileSync(path.resolve(frontendDir, '../../../server/pom.xml'), 'utf8')
const mavenVersion = rootPom.match(/<project\b[^>]*>[\s\S]*?<version>\s*([^<]+?)\s*<\/version>/)?.[1]

if (!mavenVersion) {
  console.error('Could not read the root Maven project version from ../../../server/pom.xml')
  process.exitCode = 1
} else if (frontendPackage.version !== mavenVersion) {
  console.error(`Frontend version ${frontendPackage.version} does not match Maven version ${mavenVersion}`)
  process.exitCode = 1
} else {
  console.log(`Frontend and Maven versions match: ${mavenVersion}`)
}
