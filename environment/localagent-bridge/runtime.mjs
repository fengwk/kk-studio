import { existsSync } from 'node:fs';
import { isAbsolute, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { antigravityRuntime } from '@botiverse/oar/runtimes/antigravity';
import { bottegaRuntime, createBottegaRuntime } from '@botiverse/oar/runtimes/bottega';
import { claudeRuntime } from '@botiverse/oar/runtimes/claude';
import { codebuddyRuntime } from '@botiverse/oar/runtimes/codebuddy';
import { codexRuntime } from '@botiverse/oar/runtimes/codex';
import { devinRuntime } from '@botiverse/oar/runtimes/devin';
import { dshRuntime } from '@botiverse/oar/runtimes/dsh';
import { factoryRuntime } from '@botiverse/oar/runtimes/factory';
import { grokRuntime } from '@botiverse/oar/runtimes/grok';
import { kimiRuntime } from '@botiverse/oar/runtimes/kimi';
import { museRuntime } from '@botiverse/oar/runtimes/muse';
import { opencodeRuntime } from '@botiverse/oar/runtimes/opencode';
import { createPiRuntime } from '@botiverse/oar/runtimes/pi';
import { qoderRuntime } from '@botiverse/oar/runtimes/qoder';
import { qwenRuntime } from '@botiverse/oar/runtimes/qwen';
import { atLeast, parseVersion } from './version.mjs';

const bundledOarVersion = 'bundled-oar-0.159.1';
const bottegaCli = fileURLToPath(new URL('./bottega.cjs', import.meta.url));
const bottega = existsSync(bottegaCli)
  ? createBottegaRuntime({ carried: () => ({ command: process.execPath, args: [bottegaCli] }) })
  : bottegaRuntime;

export const runtimes = new Map([
  ['claude', { runtime: claudeRuntime, questionsSince: '2.1.274', nativeAgent: true }],
  ['codex', { runtime: codexRuntime, questionsSince: '0.107.0' }],
  ['opencode', { runtime: opencodeRuntime }],
  ['pi', { runtime: createPiRuntime({ execution: 'subprocess', command: 'pi' }), stableOnly: true }],
  ['antigravity', { runtime: antigravityRuntime, stableOnly: true }],
  ['bottega', { runtime: bottega }],
  ['codebuddy', { runtime: codebuddyRuntime }],
  ['devin', { runtime: devinRuntime }],
  ['dsh', { runtime: dshRuntime }],
  ['factory', { runtime: factoryRuntime }],
  ['grok', { runtime: grokRuntime }],
  ['kimi', { runtime: kimiRuntime }],
  ['muse', { runtime: museRuntime, questions: true }],
  ['qwen', { runtime: qwenRuntime }],
  ['qoder', { runtime: qoderRuntime, stableOnly: true }],
]);

function adapter(id, registry = runtimes) {
  const selected = registry.get(id);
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

const supportsQuestions = (version, floor) => Boolean(floor && version && atLeast(version, floor));

function runtimeQuestions(selected, version) {
  return selected.questions === true || supportsQuestions(version, selected.questionsSince);
}

export function permissionMode(id, launchArgs = [], declaration = {}) {
  // OAR 0.159.1: claude/launch-args.js defaults to bypass; pi/rpc/session.js
  // cancels select/confirm/input/editor UI requests. Other policies stay native.
  if (launchArgs.some(arg => /^--(?:permission-mode|permission-prompts|dangerously-skip-permissions|allow-dangerously-skip-permissions|settings)(?:=|$)/u.test(arg))) return 'native';
  // The runtime asks the host unless the plan turns approvals off.
  if (hostApprovals(declaration)) return 'approval';
  if (id === 'claude') return 'bypass';
  if (id === 'pi') return 'prompts_denied';
  return 'native';
}

// Every runtime without a verified request path refuses the option by name.
const hostApprovals = declaration => Boolean(declaration.refusedSessionOptions) && !declaration.refusedSessionOptions.approvals;

function emptyCapabilities() {
  return { answer: false, steer: 'unsupported', compact: false, nativeAgent: false, permissionMode: 'native' };
}

export function discover(runtime) {
  // Installation checks get the same bridge environment for every operation;
  // only the opened native session needs the turn's IPC credentials.
  return runtime.installation({ env: { KK_IPC_ADDR: null, KK_EXECUTION_HANDLE: null } });
}

export async function probe(id, registry = runtimes, { launchArgs = [] } = {}) {
  const selected = adapter(id, registry);
  const { runtime, nativeAgent } = selected;
  const installation = await discover(runtime);
  if (installation.kind === 'not_found') return { runtime: id, installed: false };
  if (installation.kind === 'unsupported') {
    return { runtime: id, installed: installation.via === 'executable', supported: false, version: installation.installedVersion,
      capabilities: emptyCapabilities() };
  }
  const bundled = installation.via === 'bundled';
  const version = bundled ? bundledOarVersion : installation.version;
  const semver = bundled ? undefined : cliVersion(version);
  const declaration = runtime.sessionCapabilities(installation);
  const supported = bundled || supportsVersion(id, selected, semver);
  return {
    runtime: id, installed: true, version, supported,
    capabilities: {
      answer: supported && runtimeQuestions(selected, semver),
      steer: !supported ? 'unsupported' : declaration.steer === true ? 'supported'
        : id === 'opencode' && semver?.release[0] === '2' && atLeast(semver, '2.2.7') ? 'handshake' : 'unsupported',
      compact: supported && declaration.manualCompaction?.kind === 'supported',
      nativeAgent: supported && Boolean(nativeAgent),
      permissionMode: supported ? permissionMode(id, launchArgs, declaration) : 'native',
    },
  };
}

export async function listModels(id, cwd, registry = runtimes) {
  if (typeof cwd !== 'string' || !isAbsolute(cwd)) return { kind: 'UNSUPPORTED', detail: 'working directory must be absolute' };
  const selected = registry.get(id);
  if (!selected) return { kind: 'UNSUPPORTED', detail: 'unknown LocalAgent runtime' };
  const installation = await discover(selected.runtime);
  if (installation.kind !== 'available') {
    return { kind: 'UNSUPPORTED', detail: `CLI installation is ${installation.kind}` };
  }
  const result = await selected.runtime.listModels(installation, { cwd, timeoutMs: 8000 });
  if (result.kind === 'ok') {
    return { kind: 'OK', models: result.models.map(model => ({
      id: model.id,
      displayName: model.displayName,
      providerId: model.provider?.id,
      providerName: model.provider?.displayName,
      effortLevels: model.effortLevels ?? [],
      defaultEffort: model.defaultEffort,
      isDefault: model.default ?? false,
      disabledReason: model.disabled?.reason,
    })) };
  }
  if (result.kind === 'unauthenticated') return { kind: 'UNAUTHENTICATED', detail: result.detail };
  if (result.kind === 'unsupported') return { kind: 'UNSUPPORTED', detail: result.reason };
  throw new Error('runtime returned an invalid model list result');
}

export async function open(plan, registry = runtimes, sessionEnv = {}) {
  if (!['linux', 'darwin', 'win32'].includes(process.platform)) throw new Error('LocalAgent execution is unsupported on this host');
  const selected = adapter(plan.runtime, registry);
  const { runtime, nativeAgent } = selected;
  if (plan.nativeAgent && !nativeAgent) throw new Error('nativeAgent is not supported by this runtime');
  const installation = await discover(runtime);
  if (installation.kind !== 'available') throw new Error(`CLI installation is ${installation.kind}`);
  const bundled = installation.via === 'bundled';
  const version = bundled ? undefined : cliVersion(installation.version);
  if (!bundled && !supportsVersion(plan.runtime, selected, version)) throw new Error('CLI version is unsupported');
  const declaration = runtime.sessionCapabilities(installation);
  const launchArgs = plan.launchArgs ?? [];
  if (plan.nativeAgent && launchArgs.some(arg => arg === '--agent' || arg.startsWith('--agent='))) {
    throw new Error('launchArgs cannot override nativeAgent');
  }
  if (launchArgs.length && declaration.refusedSessionOptions?.launchArgs) {
    throw new Error(`launchArgs are not supported by ${plan.runtime}: ${declaration.refusedSessionOptions.launchArgs}`);
  }
  // Running without approvals after the host asked for them would execute tools nobody allowed.
  if (plan.approvals && !hostApprovals(declaration)) {
    throw new Error(`approvals are not supported by ${plan.runtime}: ${declaration.refusedSessionOptions?.approvals ?? 'undeclared'}`);
  }
  const append = typeof plan.appendSystemPrompt === 'string' && plan.appendSystemPrompt !== '' ? plan.appendSystemPrompt : undefined;
  let appendOption;
  if (append !== undefined) {
    const refusal = declaration.refusedSessionOptions?.appendSystemPrompt;
    if (refusal) throw new Error(`appendSystemPrompt is not supported by ${plan.runtime}: ${refusal}`);
    // Factory's droid load_session and Grok's resume retain the saved append
    // only when the option is omitted; a fresh open receives the frozen text.
    const omitOnResume = plan.runtime === 'factory' || plan.runtime === 'grok';
    if (!(plan.nativeSessionId && omitOnResume)) appendOption = append;
  }
  // Relative PATH entries resolve in the bridge, not the native session's cwd.
  const target = installation.via === 'executable' ? { ...installation, command: resolve(installation.command) } : installation;
  return runtime.withPlacement('isolated').session(target, {
    cwd: plan.cwd,
    resume: plan.nativeSessionId,
    model: plan.model,
    effort: plan.effort,
    launchArgs: plan.nativeAgent ? [...launchArgs, `--agent=${plan.nativeAgent}`] : launchArgs,
    userQuestions: runtimeQuestions(selected, version) ? 'host' : undefined,
    ...(plan.approvals ? { approvals: 'host' } : {}),
    retainedBytes: 1 << 20,
    ...(appendOption === undefined ? {} : { appendSystemPrompt: appendOption }),
    // The Go supervisor supplies these on the bridge itself. Pass them explicitly
    // as OAR session overrides as well, including across native shell resolution.
    env: { ...sessionEnv, PATH: process.env.PATH, KK_IPC_ADDR: process.env.KK_IPC_ADDR, KK_EXECUTION_HANDLE: process.env.KK_EXECUTION_HANDLE,
      // Foreground subagents otherwise omit their text; versions before 2.1.211 ignore the variable.
      ...(plan.runtime === 'claude' ? { CLAUDE_CODE_FORWARD_SUBAGENT_TEXT: '1' } : {}) },
  });
}
