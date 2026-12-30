import { LAUNCH_ARGS_UNSUPPORTED_RUNTIMES, LOCAL_RUNTIMES } from '@/shared/api/generated/local-runtimes'

export type LocalRuntimeId = (typeof LOCAL_RUNTIMES)[number]

export function isSupportedLocalRuntime(value: string): value is LocalRuntimeId {
  return (LOCAL_RUNTIMES as readonly string[]).includes(value)
}

export function runtimeSupportsLaunchArgs(runtime: string): boolean {
  return !LAUNCH_ARGS_UNSUPPORTED_RUNTIMES.has(runtime)
}

export function runtimeSupportsNativeAgent(runtime: string): boolean {
  return runtime === 'claude'
}
