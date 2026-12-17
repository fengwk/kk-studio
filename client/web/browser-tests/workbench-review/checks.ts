import type { Page, TestInfo } from '@playwright/test'
import { createPlaywrightReview } from './playwright-review.mjs'

export const locales = ['en-US', 'zh-CN'] as const
export function identity(scenario: string, locale: string) {
  return { annotation: [
    { type: 'e2e-review', description: 'workbench/' + scenario },
    { type: 'e2e-review-instance', description: locale },
  ] }
}
export async function checks(page: Page, info: TestInfo, scenario: string) {
  if (process.env.E2E_REVIEW_RUN_DIR) return createPlaywrightReview(page, info, 'workbench/' + scenario)
  return { checkpoint: (_id: string, check: () => Promise<void>) => check() }
}
