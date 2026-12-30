'use strict';

const { readFile, writeFile } = require('node:fs/promises');
const probeIde = require('./ide.cjs');

const ip = process.env.PROBE_IP;
const udp = Number(process.env.PROBE_UDP);
const key = process.env.PROBE_KEY;
const reports = '/work/reports';

async function synthetic(browser, host, expectedSecure) {
  const base = `http://${host}:8080`;
  const context = await browser.newContext();
  try {
    const page = await context.newPage();
    const consoleErrors = [];
    page.on('console', (message) => {
      if (message.type() === 'error') consoleErrors.push(message.text());
    });
    const response = await page.goto(base);
    if (!response?.ok() || !(await page.locator('body').innerText()).includes('kk-lan-probe')) {
      throw new Error('did not load the synthetic probe');
    }
    const isSecureContext = await page.evaluate(() => window.isSecureContext);
    if (isSecureContext !== expectedSecure || new URL(page.url()).origin !== base) {
      throw new Error(`${page.url()}: expected secure context ${expectedSecure}, got ${isSecureContext}`);
    }
    const second = await context.newPage();
    const secondResponse = await second.goto(base);
    const tabs = secondResponse?.ok() && (await second.locator('body').innerText()).includes('kk-lan-probe');
    if (tabs) {
      await second.evaluate(() => {
        const channel = new BroadcastChannel('l1');
        channel.onmessage = ({ data }) => {
          if (data === 'ping') channel.postMessage('pong');
        };
      });
    }

    const result = await page.evaluate(async ({ ip, udp, key, tabs, expectedSecure }) => {
      const checks = {};
      const check = async (name, action) => {
        try {
          checks[name] = { ok: true, evidence: await action() };
        } catch (error) {
          checks[name] = { ok: false, error: `${error.name}: ${error.message}` };
        }
      };
      const assert = (condition, message) => { if (!condition) throw new Error(message); };
      const hex = (bytes) => Array.from(new Uint8Array(bytes), (b) => b.toString(16).padStart(2, '0')).join('');
      const event = (target, type, ready) => new Promise((resolve, reject) => {
        const controller = new AbortController();
        const finish = (callback, value) => { controller.abort(); clearTimeout(timer); callback(value); };
        const timer = setTimeout(() => finish(reject, new Error(`${type} timed out`)), 8000);
        target.addEventListener(type, (e) => {
          if (!ready || ready()) finish(resolve, e);
        }, { signal: controller.signal });
        for (const failure of ['error', 'close']) {
          target.addEventListener(failure, (e) => finish(reject, new Error(e.message ?? `${type}: ${failure}`)), {
            signal: controller.signal,
          });
        }
        if (ready?.()) finish(resolve);
      });
      const json = async (path, body, type) => {
        const headers = { 'X-Probe-Key': key };
        if (type) headers['Content-Type'] = type;
        const response = await fetch(path, {
          method: body === undefined ? 'GET' : 'POST', headers, body, redirect: 'error', signal: AbortSignal.timeout(10000),
        });
        if (!response.ok) throw new Error(`${path}: HTTP ${response.status} ${(await response.text()).trim()}`);
        return response.json();
      };

      await check('twoTabs', () => { assert(tabs, 'second tab did not load'); return 'both documents loaded'; });
      await check('broadcastChannel', async () => {
        const channel = new BroadcastChannel('l1');
        try {
          const reply = event(channel, 'message');
          channel.postMessage('ping');
          const { data } = await reply;
          assert(data === 'pong', `unexpected tab message: ${data}`);
          return data;
        } finally { channel.close(); }
      });
      await check('websocket', async () => {
        const socket = new WebSocket(`ws://${location.host}/ws`);
        try {
          await event(socket, 'open');
          const reply = event(socket, 'message');
          socket.send('probe-ping');
          const { data } = await reply;
          assert(data === 'kk-lan-probe-echo', `unexpected fixed server reply: ${data}`);
          return data;
        } finally { socket.close(); }
      });
      const checkSecureApi = (name, api, action) => {
        if (api === undefined) {
          checks[name] = { ok: false, status: 'unsupported' };
          return;
        }
        return check(name, action);
      };
      await checkSecureApi('randomUUID', crypto.randomUUID, () => crypto.randomUUID());
      await checkSecureApi('subtle', crypto.subtle, async () => hex(await crypto.subtle.digest('SHA-256', new TextEncoder().encode('abc'))));
      await checkSecureApi('webLocks', navigator.locks, () => navigator.locks.request('l1', { signal: AbortSignal.timeout(8000) },
        (lock) => ({ name: lock.name, mode: lock.mode })));
      await checkSecureApi('serviceWorker', navigator.serviceWorker, async () => {
        const registration = await navigator.serviceWorker.register('/sw.js');
        const worker = registration.installing ?? registration.waiting ?? registration.active;
        assert(worker, 'service worker not returned after registration');
        await event(worker, 'statechange', () => worker.state === 'activated');
        return { scope: registration.scope, state: worker.state };
      });

      let bytes, png, sha256;
      await check('sha256', async () => {
        const canvas = document.createElement('canvas');
        canvas.width = 2560;
        canvas.height = 1440;
        const ctx = canvas.getContext('2d');
        ctx.fillStyle = expectedSecure ? '#713951' : '#203951';
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        for (let y = 0; y < canvas.height; y += 120) {
          ctx.fillStyle = `hsl(${y % 360}, 60%, 70%)`;
          ctx.fillRect(0, y, canvas.width, 6);
        }
        png = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'));
        assert(png && png.size < 1024 * 1024, 'expected a synthetic PNG smaller than 1 MiB');
        bytes = await png.arrayBuffer();
        // Same implementation/version as client/web/src/platform/mux/noise.ts; no Node callback.
        const noble = (await import('/hash/sha2.js')).sha256;
        const digest = expectedSecure ? async (data) => hex(await crypto.subtle.digest('SHA-256', data))
          : (data) => hex(noble(new Uint8Array(data)));
        assert(await digest(new TextEncoder().encode('abc')) === 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad', 'SHA-256 abc vector mismatch');
        const value = await digest(bytes);
        assert(value === hex(noble(new Uint8Array(bytes))), 'original digest disagrees with Noble');
        sha256 = value;
        return { engine: expectedSecure ? 'Web Crypto (cross-checked with Noble)' : '@noble/hashes/sha2.js', bytes: bytes.byteLength, sha256 };
      });
      const verifyReceipt = (receipt, transport) => assert(receipt.transport === transport
        && receipt.bytes === bytes.byteLength && receipt.sha256 === sha256, `invalid ${transport} receipt: ${JSON.stringify(receipt)}`);
      if (!sha256) {
        for (const name of ['httpUpload', 'tempPublish', 'P720', 'P1080', 'ORIGINAL']) {
          checks[name] = { ok: false, status: 'not-run', reason: 'synthetic PNG hash did not pass' };
        }
      } else {
        await check('httpUpload', async () => {
          const receipt = await json('/upload', png, 'image/png');
          verifyReceipt(receipt, 'http');
          return receipt;
        });
        try {
          const original = await json('/read?tier=ORIGINAL');
          await check('tempPublish', () => {
            assert(checks.httpUpload.ok && original.stagingAbsent && original.sha256After === sha256
              && original.originalWidth === 2560 && original.originalHeight === 1440, 'published file/digest or .part state mismatch');
            return original;
          });
        } catch (error) {
          checks.tempPublish = { ok: false, error: `${error.name}: ${error.message}` };
        }
        for (const [tier, width, height] of [['P720', 1280, 720], ['P1080', 1920, 1080], ['ORIGINAL', 2560, 1440]]) {
          await check(tier, async () => {
            const data = await json(`/read?tier=${tier}`);
            assert(data.readWidth === width && data.readHeight === height && data.sha256After === sha256
              && (tier === 'ORIGINAL' ? data.readSha256 === sha256 : data.readSha256 !== sha256), `${tier} mismatch: ${JSON.stringify(data)}`);
            return data;
          });
        }
      }
      await check('rtc', async () => {
        const peer = new RTCPeerConnection({ iceServers: [] });
        let stage = 'create offer';
        try {
          const channel = peer.createDataChannel('probe', { ordered: true });
          await peer.setLocalDescription(await peer.createOffer());
          stage = 'gather ICE';
          await event(peer, 'icegatheringstatechange', () => peer.iceGatheringState === 'complete');
          stage = 'POST /offer and validate destination';
          const answer = await json('/offer', JSON.stringify(peer.localDescription), 'application/json');
          const candidates = answer.sdp.split(/\r?\n/).filter((line) => line.startsWith('a=candidate:'));
          assert(candidates.length > 0 && candidates.every((candidate) => {
            const fields = candidate.trim().split(/\s+/);
            return fields[2]?.toLowerCase() === 'udp' && fields[4] === ip && Number(fields[5]) === udp
              && fields[6] === 'typ' && fields[7] === 'host';
          }), 'answer did not advertise only the isolated bridge UDP endpoint');
          stage = 'open data channel';
          await peer.setRemoteDescription(answer);
          await event(channel, 'open', () => channel.readyState === 'open');
          stage = 'get selected candidate pair';
          const stats = await peer.getStats();
          const transport = [...stats.values()].find((entry) => entry.type === 'transport' && entry.selectedCandidatePairId);
          const pair = stats.get(transport?.selectedCandidatePairId);
          assert(pair?.state === 'succeeded', 'no succeeded selected pair');
          const local = stats.get(pair.localCandidateId);
          const remote = stats.get(pair.remoteCandidateId);
          assert(remote.address === ip && remote.port === udp && remote.protocol === 'udp', 'unexpected selected endpoint');
          const evidence = { state: pair.state, local: [local.candidateType, local.protocol],
            remote: [remote.candidateType, remote.protocol, remote.address, remote.port] };
          if (sha256) {
            stage = 'send synthetic image and verify RTC receipt';
            const message = event(channel, 'message');
            for (let offset = 0; offset < bytes.byteLength; offset += 16 * 1024) channel.send(bytes.slice(offset, offset + 16 * 1024));
            channel.send('commit');
            evidence.receipt = JSON.parse((await message).data);
            verifyReceipt(evidence.receipt, 'rtc');
          }
          return evidence;
        } catch (error) {
          throw new Error(`${stage}: ${error.name}: ${error.message}`);
        } finally { peer.close(); }
      });
      return checks;
    }, { ip, udp, key, tabs, expectedSecure });
    return { base, isSecureContext, consoleErrors, checks: result };
  } finally {
    await context.close();
  }
}

const SECURE_APIS = ['randomUUID', 'subtle', 'webLocks', 'serviceWorker'];
const SYNTHETIC_CHECKS = [...SECURE_APIS, 'twoTabs', 'broadcastChannel', 'websocket', 'sha256', 'httpUpload',
  'tempPublish', 'P720', 'P1080', 'ORIGINAL', 'rtc'];
const IDE_CHECKS = ['load', 'secureContext', 'openEditSave', 'search', 'terminal', 'refresh', 'webview'];

function collectProbeFailures(evidence) {
  const failures = [];
  for (const label of ['bridge', 'localhost']) {
    const syntheticResult = evidence?.synthetic?.[label];
    if (!syntheticResult || syntheticResult.error || !syntheticResult.checks) {
      failures.push(`synthetic ${label}: ${syntheticResult?.error || 'probe did not complete'}`);
    } else {
      for (const name of new Set([...SYNTHETIC_CHECKS, ...Object.keys(syntheticResult.checks)])) {
        const check = syntheticResult.checks[name];
        const expectAbsent = label === 'bridge' && SECURE_APIS.includes(name);
        const passed = expectAbsent ? check?.ok === false && check.status === 'unsupported' && !check.error : check?.ok === true;
        if (!passed) {
          const reason = check?.error || check?.status || (expectAbsent && check?.ok ? 'unexpectedly available' : 'failed');
          failures.push(`synthetic ${label} ${name}: ${reason}`);
        }
      }
    }
    const ide = evidence?.ide?.[label];
    if (!ide || ide.error) {
      failures.push(`ide ${label}: ${ide?.error || 'probe did not complete'}`);
      continue;
    }
    for (const name of IDE_CHECKS) {
      if (ide[name]?.ok !== true) failures.push(`ide ${label} ${name}: ${ide[name]?.error || ide[name]?.status || 'not-run'}`);
    }
    if (ide.savedOnDisk !== true) failures.push(`ide ${label} savedOnDisk: edited line not verified`);
    if (ide.cleanupError) failures.push(`ide ${label} cleanup: ${ide.cleanupError}`);
  }
  return failures;
}

async function main() {
  const { chromium } = require('playwright');
  const browser = await chromium.launch({
    executablePath: process.env.L1_CHROMIUM,
    args: ['--no-proxy-server', `--host-resolver-rules=MAP localhost ${ip}, EXCLUDE ${ip}, MAP * ~NOTFOUND`],
  });
  const evidence = { browserVersion: browser.version(), synthetic: {}, ide: {} };
  const save = () => writeFile(`${reports}/results.json`, `${JSON.stringify(evidence, null, 2)}\n`);
  try {
    for (const [label, host, secure] of [['bridge', ip, false], ['localhost', 'localhost', true]]) {
      try { evidence.synthetic[label] = await synthetic(browser, host, secure); }
      catch (error) { evidence.synthetic[label] = { error: error.message }; }
      await save();
    }
    for (const [label, host, port] of [['bridge', ip, 8081], ['localhost', 'localhost', 8082]]) {
      try {
        const ide = await probeIde(browser, `http://${host}:${port}/`, reports, label);
        ide.savedOnDisk = (await readFile(`/work/ide-${label}/workspace/probe.md`, 'utf8')).split(/\r?\n/).includes('L1EditedLine');
        evidence.ide[label] = ide;
      } catch (error) {
        evidence.ide[label] = { error: error.message };
      }
      await save();
    }
  } finally {
    await browser.close();
  }
  await save();
  const failures = collectProbeFailures(evidence);
  if (failures.length > 0) {
    for (const failure of failures) console.error(`probe check failed: ${failure}`);
    process.exitCode = 1;
  }
}

module.exports = { collectProbeFailures };

if (require.main === module) {
  main().catch((error) => { console.error(error); process.exitCode = 1; });
}
