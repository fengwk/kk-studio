import assert from 'node:assert/strict'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'
import {
  indexMainSources,
  isQualifiedNamePattern,
  matchesAny,
} from './support/jacoco-source-index.mjs'

/**
 * JaCoCo check 命名规约守护。
 *
 * `BundleChecker` 在匹配规则前按 `JavaNames` 转换元素名称：CLASS/PACKAGE 把 `/`、`$` 转为 `.`，
 * SOURCEFILE 用 `包/文件`，BUNDLE 用 bundle 显示名（POM top-level `<name>`，缺失时取模块 artifactId）。
 * 因此 CLASS/PACKAGE 必须写能命中真实主源码的合法限定名，BUNDLE 必须写能命中 bundle 名的模式；
 * 否则规则永不命中、门禁被静默跳过。本测试沿 Maven `<modules>` 递归发现模块 POM 并逐条校验。
 */

const REPOSITORY_ROOT = repositoryRoot()
const SERVER_ROOT = path.join(REPOSITORY_ROOT, 'server')

function tagValues(xml, tag) {
  return [...xml.matchAll(new RegExp(`<${tag}>\\s*([^<\\s]+)\\s*</${tag}>`, 'gu'))].map((m) => m[1])
}

function stripComments(xml) {
  return xml.replace(/<!--[\s\S]*?-->/gu, '')
}

/** bundle 显示名：top-level `<name>`，缺失时取模块自身 artifactId（不含 `<parent>`）。 */
function bundleName(xml) {
  const clean = stripComments(xml)
  const header = clean.split(/<(?:build|dependencies|profiles|properties)\b/u)[0]
  const name = tagValues(header, 'name')[0]
  if (name) {
    return name
  }
  return tagValues(clean.replace(/<parent>[\s\S]*?<\/parent>/u, ''), 'artifactId')[0]
}

/**
 * 沿 Maven `<modules>` 递归发现模块 POM（不做全仓库目录遍历）。声明了但缺失的模块 POM 记为 violation，
 * 因为缺失的模块会让其门禁彻底失效而不被发现。
 */
function discoverModulePoms(root) {
  const poms = []
  const violations = []
  const seen = new Set()
  const queue = [path.join(root, 'pom.xml')]
  while (queue.length > 0) {
    const pomPath = queue.shift()
    if (seen.has(pomPath)) {
      continue
    }
    seen.add(pomPath)
    if (!existsSync(pomPath)) {
      violations.push(`declared module POM is missing: ${path.relative(root, pomPath)}`)
      continue
    }
    poms.push(pomPath)
    const moduleDirectory = path.dirname(pomPath)
    for (const moduleName of tagValues(stripComments(readFileSync(pomPath, 'utf8')), 'module')) {
      const modulePom = path.join(moduleDirectory, moduleName, 'pom.xml')
      if (existsSync(modulePom)) {
        queue.push(modulePom)
      } else {
        violations.push(
          `declared module is missing: ${path.relative(root, path.join(moduleDirectory, moduleName))}`,
        )
      }
    }
  }
  return { poms, violations }
}

/** 只解析 jacoco-maven-plugin 插件块中的 `<rule>`，并先剥离 XML 注释。 */
function parseJacocoRules(xml) {
  const rules = []
  const plugins = [...stripComments(xml).matchAll(/<plugin>[\s\S]*?<\/plugin>/gu)]
    .map((match) => match[0])
    .filter((block) => tagValues(block, 'artifactId').includes('jacoco-maven-plugin'))
  for (const plugin of plugins) {
    for (const block of plugin.matchAll(/<rule>([\s\S]*?)<\/rule>/gu)) {
      const body = block[1]
      const element = tagValues(body, 'element')[0]
      if (!element) {
        continue
      }
      const section = (tag) => body.match(new RegExp(`<${tag}>([\\s\\S]*?)</${tag}>`, 'u'))?.[1] ?? ''
      rules.push({
        element,
        includes: tagValues(section('includes'), 'include'),
        excludes: tagValues(section('excludes'), 'exclude'),
      })
    }
  }
  return rules
}

/** 各 element 的匹配命名空间：CLASS/PACKAGE 用主源码限定名，BUNDLE 用 bundle 显示名，其他 element 不校验。 */
function ruleNamespace(element, moduleDirectory, bundle) {
  if (element === 'CLASS' || element === 'PACKAGE') {
    const { classes, packages } = indexMainSources(moduleDirectory)
    return element === 'CLASS' ? classes : packages
  }
  if (element === 'BUNDLE') {
    return bundle ? new Set([bundle]) : null
  }
  return null
}

/** 校验全部模块 POM 的 CLASS/PACKAGE/BUNDLE 规则；SOURCEFILE 等命名规约不同，不作校验。 */
function analyzeJacocoRules(root) {
  const { poms, violations } = discoverModulePoms(root)
  const stats = { modulePomCount: 0, classOrPackageRuleCount: 0, includePatternCount: 0 }
  for (const pomPath of poms) {
    stats.modulePomCount += 1
    const relativePom = path.relative(root, pomPath).split(path.sep).join('/')
    const moduleDirectory = path.dirname(pomPath)
    const xml = readFileSync(pomPath, 'utf8')
    const bundle = bundleName(xml)
    for (const rule of parseJacocoRules(xml)) {
      if (rule.element !== 'CLASS' && rule.element !== 'PACKAGE' && rule.element !== 'BUNDLE') {
        continue
      }
      if (rule.element !== 'BUNDLE') {
        stats.classOrPackageRuleCount += 1
      }
      const namespace = ruleNamespace(rule.element, moduleDirectory, bundle)
      // BUNDLE 的 exclude 属于 bundle 命名空间，不按 CLASS/PACKAGE 规约处理。
      if (rule.element !== 'BUNDLE') {
        for (const pattern of [...rule.includes, ...rule.excludes]) {
          if (!isQualifiedNamePattern(pattern)) {
            violations.push(
              `${relativePom}: ${rule.element} rule pattern '${pattern}' is not a qualified name`,
            )
          }
        }
      }
      if (rule.includes.length === 0) {
        continue
      }
      if (namespace === null) {
        violations.push(`${relativePom}: cannot resolve bundle name for ${rule.element} rule`)
        continue
      }
      for (const pattern of rule.includes) {
        if (rule.element !== 'BUNDLE') {
          stats.includePatternCount += 1
        }
        if (isQualifiedNamePattern(pattern) || rule.element === 'BUNDLE') {
          if (!matchesAny(pattern, namespace)) {
            const subject = rule.element === 'CLASS' || rule.element === 'PACKAGE' ? 'main source' : 'bundle name'
            violations.push(
              `${relativePom}: ${rule.element} rule include '${pattern}' matches no ${subject}`,
            )
          }
        }
      }
    }
  }
  return { violations, stats }
}

/** 临时仓库 fixture：两层 `<modules>` 聚合 + 一个带 JaCoCo 规则与主源码的模块。 */
function createFixture({
  rulesXml = '',
  artifactId = 'demo-mod',
  name,
  sources = { 'demo/Existing.java': 'package demo;\nclass Existing {}\n' },
} = {}) {
  const fixtureRoot = mkdtempSync(path.join(tmpdir(), 'kk-studio-jacoco-'))
  const write = (relativePath, content) => {
    const target = path.join(fixtureRoot, relativePath)
    mkdirSync(path.dirname(target), { recursive: true })
    writeFileSync(target, content)
  }
  write('pom.xml', '<?xml version="1.0"?><project><modules><module>group</module></modules></project>\n')
  write('group/pom.xml', '<?xml version="1.0"?><project><modules><module>sub</module></modules></project>\n')
  write('group/sub/pom.xml', '<?xml version="1.0"?><project><modules><module>mod</module></modules></project>\n')
  write(
    'group/sub/mod/pom.xml',
    `<?xml version="1.0"?><project><artifactId>${artifactId}</artifactId>
${name ? `<name>${name}</name>` : ''}
<build><plugins><plugin><artifactId>jacoco-maven-plugin</artifactId>
<configuration><rules>${rulesXml}</rules></configuration></plugin></plugins></build></project>\n`,
  )
  for (const [relativePath, content] of Object.entries(sources)) {
    write(path.join('group/sub/mod/src/main/java', relativePath), content)
  }
  return fixtureRoot
}

function withFixture(options, assertions) {
  const fixtureRoot = createFixture(options)
  try {
    assertions(fixtureRoot)
  } finally {
    rmSync(fixtureRoot, { recursive: true, force: true })
  }
}

function ruleOf(element, ...patterns) {
  const includes = patterns.map((pattern) => `<include>${pattern}</include>`).join('')
  return `<rule><element>${element}</element><includes>${includes}</includes>
<limits><limit><counter>LINE</counter><value>COVEREDRATIO</value><minimum>0.90</minimum></limit></limits></rule>`
}

test('every repository CLASS/PACKAGE/BUNDLE JaCoCo rule matches the element namespace it targets', () => {
  // 本仓库门禁自身必须全部通过，且扫描到的规则/模式数量具有代表性（防止校验器静默失配）。
  const { violations, stats } = analyzeJacocoRules(SERVER_ROOT)
  assert.deepEqual(violations, [])
  assert.ok(stats.classOrPackageRuleCount >= 10, `expected >= 10 rules, got ${stats.classOrPackageRuleCount}`)
  assert.ok(stats.includePatternCount >= 50, `expected >= 50 include patterns, got ${stats.includePatternCount}`)

  // 关键类覆盖由各模块自己的 native jacoco:check 承担，不得回退到跨模块 Ant report。
  const runtimePom = readFileSync(path.join(SERVER_ROOT, 'harness/runtime/pom.xml'), 'utf8')
  const builtinPom = readFileSync(path.join(SERVER_ROOT, 'harness/agent-builtin/pom.xml'), 'utf8')
  assert.ok(parseJacocoRules(runtimePom).length > 0, 'runtime must own its native JaCoCo check')
  assert.ok(parseJacocoRules(builtinPom).length > 0, 'builtin must own its native JaCoCo check')
  assert.doesNotMatch(runtimePom, /maven-antrun-plugin/u)
  assert.doesNotMatch(builtinPom, /maven-antrun-plugin/u)
  assert.doesNotMatch(runtimePom, /org\.jacoco\.ant/u)
  assert.doesNotMatch(builtinPom, /org\.jacoco\.ant/u)
})

test('dotted and wildcard CLASS patterns matching main sources are accepted', () => {
  for (const pattern of ['demo.Existing', 'demo.*', 'demo.Ex*']) {
    withFixture({ rulesXml: ruleOf('CLASS', pattern) }, (root) => {
      assert.deepEqual(analyzeJacocoRules(root).violations, [], `pattern ${pattern}`)
    })
  }
})

test('slash CLASS pattern is rejected because JaCoCo never matches it', () => {
  withFixture({ rulesXml: ruleOf('CLASS', 'demo/Existing') }, (root) => {
    const { violations } = analyzeJacocoRules(root)
    assert.equal(violations.length, 1)
    assert.match(violations[0], /demo\/Existing' is not a qualified name/u)
  })
})

test('CLASS pattern without a real main source is rejected', () => {
  withFixture({ rulesXml: ruleOf('CLASS', 'demo.Missing') }, (root) => {
    const { violations } = analyzeJacocoRules(root)
    assert.equal(violations.length, 1)
    assert.match(violations[0], /demo\.Missing' matches no main source/u)
  })
})

test('nested-class dollar notation is rejected under the qualified-name convention', () => {
  withFixture(
    {
      rulesXml: ruleOf('CLASS', 'demo.Existing$Nested'),
      sources: { 'demo/Existing.java': 'package demo;\nclass Existing { static class Nested {} }\n' },
    },
    (root) => {
      const { violations } = analyzeJacocoRules(root)
      assert.equal(violations.length, 1)
      assert.match(violations[0], /is not a qualified name/u)
    },
  )
})

test('dotted nested-class pattern matching a real nested type is accepted', () => {
  // JaCoCo 把 `$` 归一为 `.`，因此嵌套类门禁必须写 `Outer.Nested` 才能命中真实元素。
  withFixture(
    {
      rulesXml: ruleOf('CLASS', 'demo.Existing.Nested'),
      sources: { 'demo/Existing.java': 'package demo;\nclass Existing { static class Nested {} }\n' },
    },
    (root) => {
      assert.deepEqual(analyzeJacocoRules(root).violations, [])
    },
  )
})

test('dotted nested-class pattern without a real nested type is rejected', () => {
  withFixture(
    {
      rulesXml: ruleOf('CLASS', 'demo.Existing.Missing'),
      sources: { 'demo/Existing.java': 'package demo;\nclass Existing { static class Nested {} }\n' },
    },
    (root) => {
      const { violations } = analyzeJacocoRules(root)
      assert.equal(violations.length, 1)
      assert.match(violations[0], /demo\.Existing\.Missing' matches no main source/u)
    },
  )
})

test('member indexing ignores fake types and unmatched braces in comments and escaped text blocks', () => {
  withFixture({
    rulesXml: ['Real', 'Comment', 'Text'].map((name) => ruleOf('CLASS', `demo.Existing.${name}`)).join(''),
    sources: {
      'demo/Existing.java': String.raw`package demo;
class Existing {
  /* class Comment {} } */
  String value = """
      \""" class Text {} {
      """;
  class Real {}
}
`,
    },
  }, (root) => {
    const { violations } = analyzeJacocoRules(root)
    assert.equal(violations.length, 2)
    for (const name of ['Comment', 'Text']) {
      assert.ok(violations.some((message) => message.includes(`demo.Existing.${name}' matches no main source`)))
    }
  })
})

test('nested types inside method bodies do not enter the member-class namespace', () => {
  // 局部类在 JaCoCo 中是 `Existing$1Local`，不能用 `Existing.Local` 伪装成真实成员类。
  withFixture(
    {
      rulesXml: ruleOf('CLASS', 'demo.Existing.Local'),
      sources: {
        'demo/Existing.java':
          'package demo;\nclass Existing { void run() { class Local {} } }\n',
      },
    },
    (root) => {
      const { violations } = analyzeJacocoRules(root)
      assert.equal(violations.length, 1)
      assert.match(violations[0], /demo\.Existing\.Local' matches no main source/u)
    },
  )
})

test('PACKAGE rule matches real main packages and rejects slash notation', () => {
  withFixture({ rulesXml: ruleOf('PACKAGE', 'demo') }, (root) => {
    assert.deepEqual(analyzeJacocoRules(root).violations, [])
  })
  withFixture({ rulesXml: ruleOf('PACKAGE', 'demo/') }, (root) => {
    const { violations } = analyzeJacocoRules(root)
    assert.equal(violations.length, 1)
    assert.match(violations[0], /PACKAGE rule pattern 'demo\/' is not a qualified name/u)
  })
})

test('element distinction keeps SOURCEFILE rules out of the qualified-name check', () => {
  // SOURCEFILE 用 `包/文件`，不应按 CLASS 规约被判非法。
  const rulesXml = ruleOf('CLASS', 'demo.Existing') + ruleOf('SOURCEFILE', 'demo/Existing.java')
  withFixture({ rulesXml }, (root) => {
    assert.deepEqual(analyzeJacocoRules(root).violations, [])
  })
})

test('BUNDLE rule must match the module bundle name', () => {
  // 正向：bundle 显示名 == artifactId 时命中；`<name>` 存在时优先使用它。
  withFixture({ rulesXml: ruleOf('BUNDLE', 'demo-mod') }, (root) => {
    assert.deepEqual(analyzeJacocoRules(root).violations, [])
  })
  withFixture({ rulesXml: ruleOf('BUNDLE', 'custom-display-name'), name: 'custom-display-name' }, (root) => {
    assert.deepEqual(analyzeJacocoRules(root).violations, [])
  })
})

test('BUNDLE rule with a package pattern is rejected instead of silently skipped', () => {
  // 反向：BUNDLE 只匹配 bundle 名，因此包模式 include 必须被拒绝。
  withFixture({ rulesXml: ruleOf('BUNDLE', 'demo.*') }, (root) => {
    const { violations } = analyzeJacocoRules(root)
    assert.equal(violations.length, 1)
    assert.match(violations[0], /BUNDLE rule include 'demo\.\*' matches no bundle name/u)
  })
})

test('declared module without a POM is reported instead of silently skipped', () => {
  // 缺失模块 POM 必须报 violation，否则该模块门禁会凭空消失而不被发现。
  const fixtureRoot = createFixture()
  try {
    writeFileSync(
      path.join(fixtureRoot, 'group/sub/pom.xml'),
      '<?xml version="1.0"?><project><modules><module>absent</module></modules></project>\n',
    )
    const { violations } = analyzeJacocoRules(fixtureRoot)
    assert.equal(violations.length, 1)
    assert.match(violations[0], /declared module is missing: group\/sub\/absent/u)
  } finally {
    rmSync(fixtureRoot, { recursive: true, force: true })
  }
})

test('JaCoCo rule mentions inside XML comments are ignored', () => {
  // 注释中的示例规则不应被解析为真实门禁；注释中的 <module> 也不应被当作聚合声明。
  const rulesXml = `<!-- ${ruleOf('CLASS', 'demo/Commented')} -->` + ruleOf('CLASS', 'demo.Existing')
  withFixture({ rulesXml }, (root) => {
    assert.deepEqual(analyzeJacocoRules(root).violations, [])
  })
})
