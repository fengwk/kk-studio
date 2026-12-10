import type { Page, TestInfo } from '@playwright/test'
export function createPlaywrightReview(page: Page, info: TestInfo, scenario: string): Promise<{
  checkpoint(id: string, check: () => Promise<void>): Promise<void>
}>
