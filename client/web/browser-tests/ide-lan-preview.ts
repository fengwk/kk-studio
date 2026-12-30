import { spawn } from 'node:child_process'
import { setTimeout as delay } from 'node:timers/promises'

async function startLanPreview(address: string, path: string) {
  const port = process.env.KK_BROWSER_PORT ?? '5174'
  const child = spawn(process.execPath, [
    `${process.cwd()}/node_modules/vite/bin/vite.js`,
    'preview', '--config', 'vite.browser.config.ts', '--host', address, '--port', port, '--strictPort',
  ], { cwd: process.cwd(), env: process.env, stdio: 'ignore' })
  let exit: { code: number | null; signal: NodeJS.Signals | null } | undefined
  child.once('exit', (code, signal) => { exit = { code, signal } })
  const origin = `http://${address}:${port}`
  const deadline = Date.now() + 15_000
  while (Date.now() < deadline) {
    if (exit) throw new Error(`LAN Vite preview exited before readiness (${exit.code ?? exit.signal})`)
    try {
      const response = await fetch(`${origin}${path}`, { signal: AbortSignal.timeout(1000) })
      if (response.ok) return { child, origin }
    } catch {
      // The preview server is still binding the requested interface.
    }
    await delay(100)
  }
  child.kill('SIGTERM')
  throw new Error(`LAN Vite preview did not become ready at ${origin}`)
}

export async function stopLanPreview(child: ReturnType<typeof spawn>) {
  if (child.exitCode != null || child.signalCode != null) return
  let onExit!: () => void
  let timer!: NodeJS.Timeout
  const exited = new Promise<boolean>(resolve => {
    onExit = () => resolve(true)
    child.once('exit', onExit)
    timer = setTimeout(() => resolve(false), 5000)
  })
  try {
    child.kill('SIGTERM')
    if (!await exited && child.exitCode == null && child.signalCode == null) {
      child.kill('SIGKILL')
      throw new Error('LAN Vite preview did not exit within 5s of SIGTERM')
    }
  } finally {
    clearTimeout(timer)
    child.off('exit', onExit)
  }
}

export async function withLanPreview<T>(
  address: string, path: string,
  initialize: (origin: string) => Promise<T>,
  run: (origin: string, mock: T) => Promise<void>,
) {
  const { child, origin } = await startLanPreview(address, path)
  try {
    const mock = await initialize(origin)
    await run(origin, mock)
  } catch (error) {
    try {
      await stopLanPreview(child)
    } catch (cleanupError) {
      throw new AggregateError([error, cleanupError], 'LAN IDE test and preview cleanup failed', { cause: cleanupError })
    }
    throw error
  }
  await stopLanPreview(child)
}
