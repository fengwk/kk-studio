export const CLI_PERMISSIONS = [
  'READ', 'COLLABORATE', 'ORGANIZE', 'MANAGE_AGENT',
  'MANAGE_SCHEDULE', 'MANAGE_RESOURCE', 'SHARE', 'DELETE',
] as const

export function agentPermissionMode(args: readonly string[], probed?: string | null): string | null {
  for (let index = 0; index < args.length; index++) {
    const arg = args[index]
    if (arg === '--dangerously-skip-permissions') return 'bypass'
    if (arg === '--permission-mode') return args[index + 1] || null
    if (arg.startsWith('--permission-mode=')) return arg.slice('--permission-mode='.length) || null
  }
  if (args.some(arg => /^--(?:permission-prompts|dangerously-skip-permissions|allow-dangerously-skip-permissions|settings)(?:=|$)/u.test(arg))) {
    return 'native'
  }
  return probed ?? null
}
