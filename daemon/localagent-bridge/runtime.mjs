import spawn from 'cross-spawn';
import { claudeRuntime } from '@botiverse/oar/runtimes/claude';
import { codexRuntime } from '@botiverse/oar/runtimes/codex';
import { opencodeRuntime } from '@botiverse/oar/runtimes/opencode';
import { createPiRuntime } from '@botiverse/oar/runtimes/pi';
import { antigravityRuntime } from '@botiverse/oar/runtimes/antigravity';
import { atLeast, parseVersion } from './version.mjs';

const runtimes = new Map([
  ['claude', { runtime: claudeRuntime, command: 'claude', questionsSince: '2.1.274', nativeAgent: true }],
  ['codex', { runtime: codexRuntime, command: 'codex', questionsSince: '0.107.0' }],
  ['opencode', { runtime: opencodeRuntime, command: 'opencode' }],
  ['pi', { runtime: createPiRuntime({ execution: 'subprocess', command: 'pi' }), command: 'pi', stableOnly: true }],
  ['antigravity', { runtime: antigravityRuntime, command: 'agy', stableOnly: true }],
]);

function adapter(id) {
  const selected = runtimes.get(id);
  if (!selected) throw new Error('unknown LocalAgent runtime');
  return selected;
}

function supportsVersion(id, { runtime, stableOnly }, version) {
  if (stableOnly && version.prerelease.length) return false;
  if (id === 'opencode') {
    const [major] = version.release;
    return (major === '1' && atLeast(version, '1.18.30')) || (major === '2' && atLeast(version, '2.0.27'));
  }
  return !runtime.minVersion || atLeast(version, runtime.minVersion);
}

function cliVersion(banner) {
  const version = parseVersion(banner);
  if (!version) throw new Error('CLI returned an unrecognized version');
  return version;
}

const supportsQuestions = (version, floor) => Boolean(floor && atLeast(version, floor));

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

export async function probe(id) {
  const selected = adapter(id);
  const { runtime, command, questionsSince, nativeAgent } = selected;
  const version = await versionOnly(command);
  if (version === null) return { runtime: id, installed: false };
  const semver = cliVersion(version);
  const declaration = runtime.sessionCapabilities({ kind: 'available', via: 'executable', command, version });
  const supported = supportsVersion(id, selected, semver);
  return {
    runtime: id, installed: true, version, supported,
    capabilities: {
      answer: supported && supportsQuestions(semver, questionsSince),
      steer: !supported ? 'unsupported' : declaration.steer === true ? 'supported'
        : id === 'opencode' && semver.release[0] === '2' && atLeast(semver, '2.2.7') ? 'handshake' : 'unsupported',
      compact: supported && declaration.manualCompaction?.kind === 'supported',
      nativeAgent: supported && Boolean(nativeAgent),
      piExtensions: supported && id === 'pi',
    },
  };
}

export async function open(plan) {
  if (!['linux', 'darwin', 'win32'].includes(process.platform)) throw new Error('LocalAgent execution is unsupported on this host');
  const selected = adapter(plan.runtime);
  const { runtime, questionsSince, nativeAgent } = selected;
  if (plan.nativeAgent && !nativeAgent) throw new Error('nativeAgent is not supported by this runtime');
  const installation = await runtime.installation();
  if (installation.kind !== 'available') throw new Error(`CLI installation is ${installation.kind}`);
  const version = cliVersion(installation.version);
  if (!supportsVersion(plan.runtime, selected, version)) throw new Error('CLI version is unsupported');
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
    userQuestions: supportsQuestions(version, questionsSince) ? 'host' : undefined,
    retainedBytes: 1 << 20,
    // The Go supervisor supplies these on the bridge itself. Pass them explicitly
    // as OAR session overrides as well, including across native shell resolution.
    env: { PATH: process.env.PATH, KK_IPC_ADDR: process.env.KK_IPC_ADDR, KK_EXECUTION_HANDLE: process.env.KK_EXECUTION_HANDLE },
  });
}
