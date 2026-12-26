function escapeRegExp(value) {
  return String(value).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

export async function waitForFooterEnvironment(scope, expectedName, timeout = 15_000) {
  const env = scope.locator('.thread-status-line span').first()
  await env.filter({ hasText: new RegExp(`^${escapeRegExp(expectedName)}$`) }).waitFor({
    state: 'visible',
    timeout,
  })
  return (await env.innerText()).trim()
}

export async function waitForSettledAssistantText(scope, timeout = 90_000) {
  const text = scope.locator('.thread-turn-assistant .thread-assistant-text').last()
  await text.waitFor({ state: 'visible', timeout })
  await scope.locator('.thread-working').waitFor({ state: 'detached', timeout })
  return (await text.innerText()).trim()
}
