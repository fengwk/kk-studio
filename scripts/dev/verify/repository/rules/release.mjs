import { releaseGuards } from '../release-guards.mjs'

// Paid live probes are manual; exact commands live in testing-and-ci.md.
const manualTestGates = {
  KK_STUDIO_REAL_CACHE_PROBE: 'Paid Anthropic cache probe',
  KK_STUDIO_REAL_BETA_PROBE: 'Paid Anthropic beta probe',
}

export function checkReleaseGuards(context) {
  for (const error of releaseGuards(context.root, manualTestGates)) {
    context.addError(error)
  }
}
