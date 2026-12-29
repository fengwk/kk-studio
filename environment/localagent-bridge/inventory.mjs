import { isAbsolute } from 'node:path';
import { discover, runtimes } from './runtime.mjs';

const kinds = new Set(['skills', 'commands', 'tools', 'mcpServers', 'models']);
const maxItems = 256;
const maxName = 256;
const maxDescription = 512;
const queryTimeoutMs = 8000;

function safeLabel(value, max) {
  if (typeof value !== 'string') return { text: '', truncated: false };
  const cleaned = value.replace(/\p{Cc}/gu, ' ').replace(/\s+/gu, ' ').trim();
  let text = '';
  let count = 0;
  for (const character of cleaned) {
    if (count === max) return { text: text.trimEnd(), truncated: true };
    text += character;
    count++;
  }
  return { text, truncated: false };
}

function projectItem(kind, entry) {
  if (!entry || typeof entry !== 'object') return null;
  let name;
  let description;
  if (kind === 'mcpServers') {
    name = typeof entry.name === 'string' && entry.name ? entry.name : entry.id;
  } else if (kind === 'models') {
    name = typeof entry.displayName === 'string' && entry.displayName ? entry.displayName : entry.id;
    description = entry.provider?.displayName || entry.provider?.id;
  } else {
    name = entry.name;
    description = entry.description;
  }
  const safeName = safeLabel(name, maxName);
  if (!safeName.text) return null;
  const safeDescription = safeLabel(description, maxDescription);
  return {
    item: {
      name: safeName.text,
      ...(safeDescription.text ? { description: safeDescription.text } : {}),
    },
    truncated: safeName.truncated || safeDescription.truncated,
  };
}

function projectItems(kind, rawItems, partial) {
  if (!Array.isArray(rawItems)) throw new Error('runtime returned an invalid inventory result');
  const items = [];
  let partialResult = partial;
  for (const entry of rawItems) {
    if (items.length >= maxItems) {
      partialResult = true;
      break;
    }
    const projected = projectItem(kind, entry);
    if (!projected) {
      partialResult = true;
      continue;
    }
    if (projected.truncated) partialResult = true;
    items.push(projected.item);
  }
  return { partial: partialResult, items };
}

function mapInventoryResult(kind, result) {
  if (!result || typeof result !== 'object') throw new Error('runtime returned an invalid inventory result');
  if (result.kind === 'ok') {
    const { partial, items } = projectItems(kind, result.items, Boolean(result.partial));
    return { status: 'ok', partial, items };
  }
  if (result.kind === 'unsupported') return { status: 'unsupported', partial: false, items: [] };
  if (result.kind === 'unavailable') return { status: 'unavailable', partial: false, items: [] };
  throw new Error('runtime returned an invalid inventory result');
}

function mapModelResult(result) {
  if (!result || typeof result !== 'object') throw new Error('runtime returned an invalid model list result');
  if (result.kind === 'ok') {
    const { partial, items } = projectItems('models', result.models, false);
    return { status: 'ok', partial, items };
  }
  if (result.kind === 'unauthenticated') return { status: 'unavailable', partial: false, items: [] };
  if (result.kind === 'unsupported') return { status: 'unsupported', partial: false, items: [] };
  throw new Error('runtime returned an invalid model list result');
}

export async function inventory(id, cwd, kind, registry = runtimes) {
  if (typeof cwd !== 'string' || !isAbsolute(cwd)) {
    return { status: 'unsupported', partial: false, items: [] };
  }
  if (!kinds.has(kind)) return { status: 'unsupported', partial: false, items: [] };
  const selected = registry.get(id);
  if (!selected) return { status: 'unsupported', partial: false, items: [] };
  const installation = await discover(selected.runtime);
  if (installation.kind !== 'available') return { status: 'unsupported', partial: false, items: [] };
  if (kind === 'models') {
    if (typeof selected.runtime.listModels !== 'function') {
      return { status: 'unsupported', partial: false, items: [] };
    }
    const result = await selected.runtime.listModels(installation, { cwd, timeoutMs: queryTimeoutMs });
    return mapModelResult(result);
  }
  if (typeof selected.runtime[kind] !== 'function') {
    return { status: 'unsupported', partial: false, items: [] };
  }
  const result = await selected.runtime[kind](installation, { cwd, timeoutMs: queryTimeoutMs });
  return mapInventoryResult(kind, result);
}
