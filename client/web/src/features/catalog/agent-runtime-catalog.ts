import { LOCAL_RUNTIMES } from '@/shared/api/generated/local-runtimes'

export { LOCAL_RUNTIMES }

export type LocalRuntimeId = (typeof LOCAL_RUNTIMES)[number]

export const SKILLS_UNSUPPORTED_RUNTIMES: ReadonlySet<string> = new Set(['codebuddy', 'devin'])
export const LAUNCH_ARGS_UNSUPPORTED_RUNTIMES: ReadonlySet<string> = new Set(['pi', 'dsh', 'bottega'])

export function isSupportedLocalRuntime(value: string): value is LocalRuntimeId {
  return (LOCAL_RUNTIMES as readonly string[]).includes(value)
}

/** Empty means the runtime has not been chosen yet; only the known append-less runtimes are rejected. */
export function runtimeSupportsSkills(runtime: string): boolean {
  return !SKILLS_UNSUPPORTED_RUNTIMES.has(runtime)
}

export function runtimeSupportsLaunchArgs(runtime: string): boolean {
  return !LAUNCH_ARGS_UNSUPPORTED_RUNTIMES.has(runtime)
}

export function runtimeSupportsNativeAgent(runtime: string): boolean {
  return runtime === 'claude'
}
