import { Console } from 'node:console';
import spawn from 'cross-spawn';
import { claudeRuntime } from '@botiverse/oar/runtimes/claude';
import { codexRuntime } from '@botiverse/oar/runtimes/codex';
import { opencodeRuntime } from '@botiverse/oar/runtimes/opencode';
import { createPiRuntime } from '@botiverse/oar/runtimes/pi';
import { antigravityRuntime } from '@botiverse/oar/runtimes/antigravity';
import { serve } from './protocol.mjs';

const runtimes = new Map([
  ['claude', { runtime: claudeRuntime, command: 'claude', questionsSince: '2.1.274', nativeAgent: true }],
  ['codex', { runtime: codexRuntime, command: 'codex', questionsSince: '0.107.0' }],
  ['opencode', { runtime: opencodeRuntime, command: 'opencode' }],
  ['pi', { runtime: createPiRuntime({ execution: 'subprocess', command: 'pi' }), command: 'pi' }],
  ['antigravity', { runtime: antigravityRuntime, command: 'agy' }],
]);

globalThis.console = new Console(process.stderr, process.stderr);

function adapter(id) {
  const selected = runtimes.get(id);
  if (!selected) throw new Error('unknown LocalAgent runtime');
  return selected;
}

function atLeast(version, floor) {
  const parts = version?.match(/^(\d+)\.(\d+)\.(\d+)$/u)?.slice(1).map(Number);
  if (!parts) return false;
  const minimum = floor.split('.').map(Number);
  const changed = parts.findIndex((part, index) => part !== minimum[index]);
  return changed === -1 || parts[changed] > minimum[changed];
}

function versionOnly(command) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, ['--version'], { stdio: ['ignore', 'pipe', 'ignore'], windowsHide: true });
    let output = '';
    let tooLong = false;
    child.stdout.setEncoding('utf8').on('data', chunk => {
      if (tooLong) return;
      output += chunk;
      if (output.length > 4096) {
        tooLong = true;
        child.kill('SIGKILL');
      }
    });
    const timer = setTimeout(() => child.kill('SIGKILL'), 8000);
    child.on('error', error => {
      if (error.code === 'ENOENT') resolve(null);
      else reject(new Error('cannot execute the CLI version probe'));
    });
    child.on('close', code => {
      clearTimeout(timer);
      if (code !== 0 || tooLong) reject(new Error('CLI version probe failed'));
      else resolve(output.trim());
    });
  });
}

async function probe(id) {
  const { runtime, command, questionsSince, nativeAgent } = adapter(id);
  const version = await versionOnly(command);
  if (version === null) return { runtime: id, installed: false };
  const semver = version.match(/\d+\.\d+\.\d+(?:-[\w.-]+)?/u)?.[0];
  if (!semver) throw new Error('CLI returned an unrecognized version');
  const declaration = runtime.sessionCapabilities({ kind: 'available', via: 'executable', command, version });
  const supported = id === 'opencode'
    ? (semver.startsWith('1.') && atLeast(semver, '1.18.30')) || (semver.startsWith('2.') && atLeast(semver, '2.0.27'))
    : !runtime.minVersion || atLeast(semver, runtime.minVersion);
  return {
    runtime: id, installed: true, version, supported,
    capabilities: {
      answer: supported && Boolean(questionsSince && atLeast(semver, questionsSince)),
      steer: !supported ? 'unsupported' : declaration.steer === true ? 'supported'
        : id === 'opencode' && semver.startsWith('2.') && atLeast(semver, '2.2.7') ? 'handshake' : 'unsupported',
      compact: supported && declaration.manualCompaction?.kind === 'supported',
      nativeAgent: supported && Boolean(nativeAgent),
      piExtensions: supported && id === 'pi',
    },
  };
}

async function open(plan) {
  // macOS lacks subreaper adoption for an OAR subprocess that starts a detached session.
  if (!['linux', 'win32'].includes(process.platform)) throw new Error('LocalAgent execution is unsupported on this host');
  const { runtime, questionsSince, nativeAgent } = adapter(plan.runtime);
  if (plan.nativeAgent && !nativeAgent) throw new Error('nativeAgent is not supported by this runtime');
  const installation = await runtime.installation();
  if (installation.kind !== 'available') throw new Error(`CLI installation is ${installation.kind}`);
  const version = installation.version?.match(/\d+\.\d+\.\d+(?:-[\w.-]+)?/u)?.[0];
  const launchArgs = plan.launchArgs ?? [];
  if (plan.nativeAgent && launchArgs.some(arg => arg === '--agent' || arg.startsWith('--agent='))) {
    throw new Error('launchArgs cannot override nativeAgent');
  }
  return runtime.withPlacement('isolated').session(installation, {
    cwd: plan.cwd,
    resume: plan.nativeSessionId,
    model: plan.model,
    effort: plan.effort,
    launchArgs: plan.nativeAgent ? [...launchArgs, `--agent=${plan.nativeAgent}`] : launchArgs,
    userQuestions: questionsSince && atLeast(version, questionsSince) ? 'host' : undefined,
    // The Go supervisor supplies these on the bridge itself. Pass them explicitly
    // as OAR session overrides as well, including across native shell resolution.
    env: { PATH: process.env.PATH, KK_IPC_ADDR: process.env.KK_IPC_ADDR, KK_EXECUTION_HANDLE: process.env.KK_EXECUTION_HANDLE },
  });
}

if (process.argv[2] === '--probe') {
  try {
    process.stdout.write(`${JSON.stringify(await probe(process.argv[3]))}\n`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
} else {
  serve(open);
}
