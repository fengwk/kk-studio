/** Display identity outside environment groups; historical callers supply the saved name. */
export function formatAgentLabel(name: string, environmentName?: string | null): string {
  return environmentName ? `${name} · ${environmentName}` : name
}
