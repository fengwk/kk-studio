// Run with the packaged Node; never probe or launch a native CLI here.
import { createHash } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import path from 'node:path'

const [distribution, expectedVersion] = process.argv.slice(2)
const read = name => readFileSync(path.join(distribution, name))
const manifest = JSON.parse(read('runtime-manifest.json'))
const extension = JSON.parse(read('ide-extension/package.json'))
if (manifest.daemonVersion !== expectedVersion || extension.version !== expectedVersion) {
  throw new Error('packaged manifest and IDE extension must match the kk-cli version and archive name')
}
const node = manifest.localAgentNode
if (node?.source !== 'code-server' || Number(process.versions.node.split('.')[0]) < 24 ||
    process.versions.node !== node.version) {
  throw new Error(`packaged Node ${process.versions.node} does not match the LocalAgent manifest`)
}
const license = createHash('sha256').update(read('runtime/localagent/LICENSE.node')).digest('hex')
if (license !== node.licenseSha256) throw new Error('packaged Node license SHA256 mismatch')
const bundle = 'runtime/localagent/bridge.mjs'
if (!read(bundle).includes(Buffer.from('@botiverse/oar/LICENSE'))) {
  throw new Error('packaged bridge lacks the bundled OAR license')
}
const bottega = 'runtime/localagent/bottega.cjs'
if (existsSync(path.join(distribution, bottega)) && !read(bottega).includes(Buffer.from('@botiverse/bottega/LICENSE'))) {
  throw new Error('packaged bottega CLI lacks its bundled license')
}
for (const file of [bundle, ...(existsSync(path.join(distribution, bottega)) ? [bottega] : [])]) {
  const result = spawnSync(process.execPath, ['--check', path.join(distribution, file)], { stdio: 'inherit' })
  if (result.status !== 0) throw new Error(`packaged LocalAgent bridge failed the Node syntax check: ${file}`)
}
console.log(`LocalAgent bundle and Node ${node.version} ok`)
