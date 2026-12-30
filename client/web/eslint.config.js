import js from '@eslint/js'
import globals from 'globals'
import reactHooks from 'eslint-plugin-react-hooks'
import reactRefresh from 'eslint-plugin-react-refresh'
import tseslint from 'typescript-eslint'
import path from 'node:path'

// Cross-feature entry points currently allowed; `entry/*` allows the whole feature-owned slice.
// New dependencies require review.
const featureDependencies = {
  settings: ['catalog/agent-capability-candidates'],
  thread: ['account/account-context', 'catalog', 'environment/DaemonUpgradeButton', 'environment/ide/IdeOpenButton', 'chat-space/pane-target', 'chat-space/queries', 'chat-space/chat-space-tree-query', 'chat-space/HostDirectoryField', 'chat-space/SidebarSection'],
  catalog: ['environment/environment-queries', 'environment/local-resources', 'account/account-context', 'chat-space/chat-space-api', 'chat-space/queries', 'chat-space/useAgentSharingSkills'],
  environment: ['account/account-context', 'chat-space/pane-target', 'chat-space/chat-space-api', 'chat-space/queries', 'chat-space/SidebarSection', 'chat-space/useSpaceWrite', 'chat-space/useAgentSharingSkills'],
}

function assertAcyclic(dependencies) {
  const visited = new Set()
  function visit(feature, chain) {
    if (chain.includes(feature)) {
      throw new Error(`Cyclic feature dependency: ${[...chain, feature].join(' -> ')}.`)
    }
    if (visited.has(feature)) return
    for (const entry of dependencies[feature] ?? []) visit(entry.split('/')[0], [...chain, feature])
    visited.add(feature)
  }
  for (const feature of Object.keys(dependencies)) visit(feature, [])
}
assertAcyclic(featureDependencies)

// Shared library code is the lowest layer: UI components consume it, never the reverse.
const sharedOuterLayers = ['app', 'features', 'platform'].flatMap((layer) => [
  `@/${layer}`, `@/${layer}/*`, `../${layer}`, `../${layer}/*`,
  `../../${layer}`, `../../${layer}/*`, `../../../${layer}`, `../../../${layer}/*`,
])

function resolveImport(filename, specifier) {
  if (typeof specifier !== 'string') return null
  if (specifier.startsWith('@/')) return path.resolve(srcRoot, specifier.slice(2))
  return specifier.startsWith('.') ? path.resolve(path.dirname(filename), specifier) : null
}

function runtimeSlices(slices, message) {
  return {
    meta: { type: 'problem', schema: [] },
    create(context) {
      function check(node) {
        const source = node.source ?? node.moduleReference?.expression
        const target = resolveImport(context.filename, source?.value?.trim())
        if (!target) return
        const [slice] = path.relative(runtimeRoot.toLowerCase(), target.toLowerCase()).split(path.sep)
        if (slices.includes(slice)) context.report({ node: source, message })
      }
      return {
        ImportDeclaration: check,
        TSImportEqualsDeclaration: check,
        ExportNamedDeclaration: check,
        ExportAllDeclaration: check,
      }
    },
  }
}

const srcRoot = path.resolve(import.meta.dirname, 'src')
const featureRoot = path.join(srcRoot, 'features')
const runtimeRoot = path.join(featureRoot, 'thread/runtime')

const featureBoundary = {
  meta: { type: 'problem', schema: [], messages: {
    forbidden: 'Unregistered cross-feature dependency: {{entry}}.',
    app: 'Features must not depend on app code.',
  } },
  create(context) {
    const owner = path.relative(featureRoot, context.filename).split(path.sep)[0]
    function check(node) {
      const source = node.source ?? node.parameter
      const target = resolveImport(context.filename, source?.value)
      if (!target) return
      const [layer, ...segments] = path.relative(srcRoot, target).split(path.sep)
      if (layer === 'app') {
        context.report({ node: source, messageId: 'app' })
        return
      }
      if (layer !== 'features' || segments[0] === owner) return
      const entry = segments.join('/')
      const allowed = featureDependencies[owner] ?? []
      if (!allowed.some((dependency) =>
        dependency.endsWith('/*')
          ? entry.startsWith(dependency.slice(0, -1))
          : entry === dependency,
      )) {
        context.report({ node: source, messageId: 'forbidden', data: { entry } })
      }
    }
    return {
      ImportDeclaration: check,
      ExportNamedDeclaration: check,
      ExportAllDeclaration: check,
      ImportExpression: check,
      TSImportType: check,
    }
  },
}

export default tseslint.config(
  { ignores: ['dist', 'coverage', '.reports'] },
  {
    files: ['src/features/**/*.{ts,tsx}'],
    ignores: ['src/features/**/*.test.{ts,tsx}', 'src/features/**/__tests__/**'],
    plugins: { architecture: { rules: { 'feature-dependencies': featureBoundary } } },
    rules: { 'architecture/feature-dependencies': 'error' },
  },
  {
    files: ['**/*.{ts,tsx}'],
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    languageOptions: {
      ecmaVersion: 2020,
      globals: globals.browser,
    },
    plugins: {
      'react-hooks': reactHooks,
      'react-refresh': reactRefresh,
    },
    rules: {
      ...reactHooks.configs.recommended.rules,
      // React Compiler is not enabled; existing state synchronization effects are covered by component tests.
      'react-hooks/set-state-in-effect': 'off',
      '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_' }],
      'react-refresh/only-export-components': ['warn', { allowConstantExport: true }],
    },
  },
  {
    files: ['src/**/*.{ts,tsx}'],
    ignores: ['src/**/*.test.{ts,tsx}', 'src/**/__tests__/**'],
    rules: {
      'no-restricted-syntax': [
        'error',
        {
          selector: 'JSXOpeningElement[name.name="select"]',
          message: 'Use the shared Select component instead of a native <select>.',
        },
      ],
    },
  },
  {
    files: ['src/shared/**/*.{ts,tsx}'],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: sharedOuterLayers,
              message:
                'Shared layers must not depend on platform, feature, or app code.',
            },
          ],
        },
      ],
    },
  },
  {
    files: ['src/shared/lib/**/*.{ts,tsx}'],
    ignores: ['src/shared/lib/**/*.test.{ts,tsx}'],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: [...sharedOuterLayers, '@/shared/ui', '@/shared/ui/*', '../ui/*'],
              message:
                'Shared library code must not depend on UI components, platform, feature, or app code.',
            },
          ],
        },
      ],
    },
  },
  {
    files: ['src/features/thread/runtime/thread-timeline/**/*.{ts,tsx}'],
    ignores: [
      'src/features/thread/runtime/thread-timeline/thread-timeline-types.ts',
      'src/features/thread/runtime/thread-timeline/**/*.test.{ts,tsx}',
    ],
    plugins: { runtime: { rules: { timeline: runtimeSlices(
      ['thread-panel', 'panes', 'queries', 'controllers'],
      'Timeline projection must not depend on presentation, query, or controller code.',
    ) } } },
    rules: { 'runtime/timeline': 'error' },
  },
  {
    files: ['src/features/thread/runtime/queries/**/*.{ts,tsx}'],
    ignores: ['src/features/thread/runtime/queries/**/*.test.{ts,tsx}'],
    plugins: { runtime: { rules: { queries: runtimeSlices(
      ['controllers', 'panes', 'thread-draft'],
      'Queries only read; hooks that drive operations belong in controllers.',
    ) } } },
    rules: { 'runtime/queries': 'error' },
  },
  {
    files: [
      'src/features/thread/runtime/thread-panel/**/*.{ts,tsx}',
      'src/features/thread/runtime/thread-timeline/thread-timeline-types.ts',
    ],
    plugins: { runtime: { rules: { panel: runtimeSlices(
      ['queries', 'controllers'],
      'Portable thread panel receives query results and controller actions from the layer above.',
    ) } } },
    rules: {
      'runtime/panel': 'error',
      'no-restricted-imports': [
        'error',
        {
          paths: [
            {
              name: '@tanstack/react-query',
              message: 'Portable thread presentation must receive data through props.',
            },
            {
              name: '@/features/thread/runtime/thread-timeline/thread-timeline',
              message: 'Import the pure thread-timeline-types contract instead of the Harness adapter barrel.',
            },
          ],
          patterns: [
            {
              group: [
                '@tanstack/react-query/*',
              ],
              message:
                'Portable thread presentation must not depend on query infrastructure or another feature presentation layer.',
            },
            {
              group: [
                // Backend/Harness API surface: raw client, service and codec modules.
                '@/shared/api/client',
                '@/shared/api/*-service',
                '@/shared/api/*-codec',
                // Catch-all: feature presentation layers stay outside the portable panel.
                // Allowed local presentation modules are restored by the leading `!` patterns.
                '@/features/*',
                '!@/features/thread',
                '!@/features/thread/*',
                // Allowed: read-only model/execution label formatting.
                '!@/features/catalog',
              ],
              message:
                'Portable thread panel must not depend on API clients, query infrastructure, or other product features; pass data through props.',
            },
          ],
        },
      ],
    },
  },
  {
    files: ['src/platform/**/*.{ts,tsx}'],
    ignores: ['src/platform/**/*.test.{ts,tsx}', 'src/platform/**/__tests__/**'],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: [
                '@/app',
                '@/app/*',
                '@/features',
                '@/features/*',
                '../*/app',
                '../*/app/*',
                '../*/features',
                '../*/features/*',
                '../app',
                '../app/*',
                '../features',
                '../features/*',
                '../../app',
                '../../app/*',
                '../../features',
                '../../features/*',
                '../../../app',
                '../../../app/*',
                '../../../features',
                '../../../features/*',
              ],
              message: 'Production platform code must not depend on app or features.',
            },
          ],
        },
      ],
    },
  },
  {
    files: ['src/platform/mux/**/*.{ts,tsx}'],
    ignores: [
      'src/platform/mux/**/*.test.{ts,tsx}',
      'src/platform/mux/**/__tests__/**',
    ],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: [
                '@/app',
                '@/app/*',
                '@/features',
                '@/features/*',
                '@/platform/app-events',
                '@/platform/app-events/*',
                '../*/app',
                '../*/app/*',
                '../*/features',
                '../*/features/*',
                '../app',
                '../app/*',
                '../features',
                '../features/*',
                '../app-events',
                '../app-events/*',
                '../../app',
                '../../app/*',
                '../../features',
                '../../features/*',
                '../../../app',
                '../../../app/*',
                '../../../features',
                '../../../features/*',
              ],
              message: 'Platform Mux transport must not depend on app-events, features, or app.',
            },
          ],
        },
      ],
    },
  },
  {
    files: ['src/shared/api/**/*.ts'],
    rules: {
      '@typescript-eslint/no-explicit-any': 'off',
    },
  },
)
