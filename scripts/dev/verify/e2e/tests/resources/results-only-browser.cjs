const { appendFileSync, writeFileSync } = require('node:fs')

function newPage() {
  if (process.env.FAIL_PAGE === 'true') throw new Error('newPage failed')
  const handlers = new Map()
  let url
  let echo
  const waitFor = async () => {}
  const button = { waitFor, click: async () => {}, last: () => button }
  // The create action lives in the page heading; the environment grid holds no create button.
  const heading = { filter: () => ({ getByRole: () => button }) }
  const grid = { waitFor, getByRole: () => ({ count: async () => 0 }) }
  const card = {
    count: async () => 1,
    locator: () => ({ allInnerTexts: async () => ['Install', 'Manage', 'Edit', 'Delete Environment'] }),
    getByRole: () => button,
  }
  const manageDialog = {
    waitFor,
    locator: () => ({ allInnerTexts: async () => ['Update Daemon', 'Uninstall'] }),
    getByRole: () => button,
  }
  return {
    on: (event, handler) => handlers.set(event, handler),
    async goto(target) {
      url = target
      if (new URL(target).pathname === '/settings/environments') {
        const response = await fetch(new URL('/mock-provider/responses', target))
        echo = await response.text()
        handlers.get('pageerror')(new Error(echo))
        handlers.get('console')({ type: () => 'error', text: () => `TypeError: ${echo}` })
      }
      return { ok: () => true, status: () => 200 }
    },
    waitForFunction: waitFor,
    waitForTimeout: waitFor,
    locator(selector) {
      if (selector === 'main.account-gate form.sign-in-form') return { count: async () => 0 }
      if (selector === 'header') return heading
      if (selector === '.resource-grid') return grid
      if (selector === '.environment-card') return { count: async () => 1, filter: () => ({ first: () => card, count: async () => 1 }), first: () => card }
      if (selector === 'body') return { innerText: async () => echo }
      throw new Error(`Unexpected fixture selector: ${selector}`)
    },
    getByRole: (role) => role === 'dialog' ? manageDialog : button,
    title: async () => 'Fixture',
    url: () => url,
    screenshot: async ({ path }) => writeFileSync(path, echo),
  }
}

exports.chromium = {
  launch: async () => ({
    newContext: async () => ({ newPage: async () => newPage() }),
    close: async () => {
      if (process.env.CLOSED_LOG) appendFileSync(process.env.CLOSED_LOG, 'closed')
    },
  }),
}
