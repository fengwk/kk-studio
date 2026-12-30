// @vitest-environment node
import { ESLint } from 'eslint'
import { expect, it } from 'vitest'

const eslint = new ESLint()
const query = 'queries/useActiveThreadTree'

it.each([
  ['', '../'],
  ['', '@/features/thread/runtime/'],
  ['messages/', '../../'],
  ['messages/', '@/features/thread/runtime/'],
])('enforces panel boundaries in thread-panel/%s with prefix %s', async (directory, prefix) => {
  const filePath = `src/features/thread/runtime/thread-panel/${directory}View.tsx`
  const [result] = await eslint.lintText(
    `import '${prefix}${query}'\nimport '${prefix}thread-panel/visibility'`,
    { filePath },
  )
  expect(result.messages).toMatchObject([
    { line: 1, severity: 2, message: expect.stringContaining('Portable thread panel receives query results') },
  ])
})
