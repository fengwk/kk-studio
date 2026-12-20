import { mkdir, readdir, readFile, writeFile } from 'node:fs/promises';
import { isBuiltin } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const test = process.argv.includes('--test');
const result = await build({
  entryPoints: [test ? 'fixture.mjs' : 'main.mjs'],
  outfile: test ? 'dist/fixture.mjs' : 'dist/bridge.mjs',
  bundle: true,
  platform: 'node',
  // OAR's OpenCode adapter uses jsonc-parser; its UMD entry hides relative requires.
  alias: { 'jsonc-parser': 'jsonc-parser/lib/esm/main.js' },
  target: 'node24',
  format: 'esm',
  write: test,
  metafile: !test,
  // CJS dependencies in the ESM bundle still need to load Node builtins.
  banner: { js: 'import { createRequire as kkBridgeCreateRequire } from "node:module"; const require = kkBridgeCreateRequire(import.meta.url);' },
  plugins: [{
    name: 'headless-bundle',
    setup(build) {
      // Preserve missing-module behavior for optional native accelerators,
      // color detection and enterprise Kerberos in a standalone JS file.
      build.onResolve({ filter: /^(supports-color|bufferutil|utf-8-validate|kerberos)$/ }, args => ({ path: args.path, namespace: 'excluded' }));
      build.onLoad({ filter: /.*/, namespace: 'excluded' }, () => ({ contents: 'throw new Error("optional module is not installed");' }));
      // Runtime descriptors keep their names; the bridge neither uses nor redistributes brand art.
      build.onLoad({ filter: /[\\/]@botiverse[\\/]oar[\\/]dist[\\/]brands\.js$/ }, async ({ path }) => {
        const source = await readFile(path, 'utf8');
        const contents = source.replace(/`data:image\/svg\+xml,\$\{encodeURIComponent\("(?:\\.|[^"\\])*"\)\}`/gu, '""');
        if (source === contents || contents.includes('data:image/')) throw new Error('unexpected OAR brand module');
        return { contents };
      });
    },
  }],
});
if (!test) {
  const external = Object.values(result.metafile.outputs).flatMap(output => output.imports)
    .filter(entry => entry.external && !isBuiltin(entry.path));
  if (external.length) throw new Error(`Bridge has unbundled dependencies: ${JSON.stringify(external)}`);

  // Retain supplied license files for the packages actually present in the bundle.
  const roots = new Set(Object.keys(result.metafile.inputs).map(input =>
    /^(.*\bnode_modules\/(?:@[^/]+\/)?[^/]+)\//u.exec(input)?.[1]).filter(Boolean));
  // The optional Bottega CLI is a separate single-file executable next to the
  // bridge; its license and notice belong with the notices of the packages it
  // runs alongside.
  const bottegaRoot = 'node_modules/@botiverse/bottega';
  let bottegaBundle;
  try {
    bottegaBundle = await readFile(fileURLToPath(import.meta.resolve('@botiverse/bottega/bottega.cjs')));
    roots.add(bottegaRoot);
  } catch {
    bottegaBundle = undefined;
  }
  const notices = [];
  for (const root of [...roots].sort()) {
    const files = await readdir(root, { withFileTypes: true });
    for (const file of files.filter(file => file.isFile() && /^(licen[cs]e|notice|copying)([.-].*)?$/iu.test(file.name)).sort((a, b) => a.name.localeCompare(b.name, 'en'))) {
      notices.push(`${root}/${file.name}\n${await readFile(join(root, file.name), 'utf8')}`);
    }
  }
  const footer = notices.join('\n\n').split(/\r\n?|\n|\u2028|\u2029/u).map(line => `// ${line.trimEnd()}`).join('\n');
  const [output] = result.outputFiles;
  await mkdir(dirname(output.path), { recursive: true });
  await writeFile(output.path, `${output.text}\n${footer}\n`);
  if (bottegaBundle !== undefined) {
    const bottegaNotices = [];
    for (const file of (await readdir(bottegaRoot, { withFileTypes: true })).filter(file =>
      file.isFile() && /^(licen[cs]e|notice|copying)([.-].*)?$/iu.test(file.name)).sort((a, b) => a.name.localeCompare(b.name, 'en'))) {
      bottegaNotices.push(`${bottegaRoot}/${file.name}\n${await readFile(join(bottegaRoot, file.name), 'utf8')}`);
    }
    const bottegaFooter = bottegaNotices.join('\n\n').split(/\r\n?|\n|\u2028|\u2029/u).map(line => `// ${line.trimEnd()}`).join('\n');
    await writeFile(join(dirname(output.path), 'bottega.cjs'), `${bottegaBundle}\n${bottegaFooter}\n`);
  }
}
