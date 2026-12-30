import assert from 'node:assert/strict'
import {
    chmodSync,
    existsSync,
    mkdirSync,
    readFileSync,
    readdirSync,
    rmSync,
    symlinkSync,
    writeFileSync,
} from 'node:fs'
import { mkdtempSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const SCRIPT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/supply-chain/run.sh')
const SUPPLY_CHAIN_SOURCES = readdirSync(path.dirname(SCRIPT))
    .filter(name => name.endsWith('.sh'))
    .sort()
    .map(name => readFileSync(path.join(path.dirname(SCRIPT), name), 'utf8'))
    .join('\n')
const POM = path.join(REPOSITORY_ROOT, 'server/pom.xml')
const PLATFORM_POM = path.join(REPOSITORY_ROOT, 'server/platform/runtime/pom.xml')
const WEB_POM = path.join(REPOSITORY_ROOT, 'server/web/pom.xml')
const SUPPRESSIONS = path.join(
    REPOSITORY_ROOT,
    'config/supply-chain/dependency-check-suppressions.xml',
)
const NVD_DATAFEED_ARGUMENT =
    '-DnvdDatafeedUrl=https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-{0}.json.gz'
const NPM_AUDIT_REGISTRY = 'https://registry.npmjs.org'

// 防止测试入口因目录重组而静默执行零个用例；不能递归调用 test 子命令。
test('test entrypoint points to the existing sibling test suite', () => {
    const script = readFileSync(SCRIPT, 'utf8')
    assert.match(script, /exec node --test "\$SCRIPT_DIR\/tests"\/\*\.test\.mjs/)
    assert.ok(readdirSync(path.join(path.dirname(SCRIPT), 'tests'))
        .some((name) => name.endsWith('.test.mjs')))
})

const validBom = JSON.stringify({ bomFormat: 'CycloneDX', specVersion: '1.5', version: 1, components: [] })
const appId = `sha256:${'1'.repeat(64)}`
const daemonId = `sha256:${'2'.repeat(64)}`

function createFakeToolchain() {
    const root = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-supply-chain-test-'))
    const bin = path.join(root, 'bin')
    const javaHome = path.join(root, 'jdk')
    mkdirSync(bin, { recursive: true })
    mkdirSync(path.join(javaHome, 'bin'), { recursive: true })

    writeFileSync(
        path.join(javaHome, 'bin/java'),
        '#!/usr/bin/env bash\nexit 0\n',
    )
    chmodSync(path.join(javaHome, 'bin/java'), 0o755)

    writeFileSync(
        path.join(bin, 'mvn'),
        `#!/usr/bin/env bash
set -euo pipefail
if [[ -n "\${FAKE_MVN_ARGS_FILE:-}" ]]; then
    printf '%s\\n' "$@" >"$FAKE_MVN_ARGS_FILE"
fi
report_dir=
for arg in "$@"; do
    case "$arg" in
        -Dsupply-chain.report.directory=*) report_dir="\${arg#*=}" ;;
    esac
done
[[ -n "$report_dir" ]]
mkdir -p "$report_dir"
if [[ " $* " == *" -Ddependency-check.skip=true "* ]]; then
    bom='${validBom}'
    printf '%s\\n' "\${FAKE_BACKEND_BOM:-$bom}" >"$report_dir/bom.json"
else
    printf '%s\\n' '<html>fake dependency-check report</html>' >"$report_dir/dependency-check-report.html"
    if [[ "\${FAKE_MVN_REPORT_VULNERABILITY:-}" == true ]]; then
        printf '%s\\n' '{"dependencies":[{"fileName":"fake-vulnerable.jar","packages":[{"id":"pkg:maven/example:fake-vulnerable@1.0.0"}],"vulnerabilities":[{"name":"CVE-2099-0001","cvssv3":{"baseScore":5.3}}]}]}' >"$report_dir/dependency-check-report.json"
    else
        printf '%s\\n' '{"dependencies":[]}' >"$report_dir/dependency-check-report.json"
    fi
    printf '%s\\n' '{"version":"2.1.0","runs":[]}' >"$report_dir/dependency-check-report.sarif"
fi
`,
    )
    chmodSync(path.join(bin, 'mvn'), 0o755)

    writeFileSync(
        path.join(bin, 'npm'),
        `#!/usr/bin/env bash
set -euo pipefail
if [[ -n "\${FAKE_NPM_ARGS_FILE:-}" ]]; then
    printf '%s\\n' "$@" >>"$FAKE_NPM_ARGS_FILE"
fi
case " $* " in
    *" sbom "*)
        bom='${validBom}'
        printf '%s\\n' "\${FAKE_FRONTEND_BOM:-$bom}"
        ;;
    *" audit "*)
        registry=
        for arg in "$@"; do
            case "$arg" in
                --registry=*) registry="\${arg#*=}" ;;
            esac
        done
        configured_mirror="\${npm_config_registry:-\${NPM_CONFIG_REGISTRY:-}}"
        effective_registry="\${registry:-\$configured_mirror}"
        if [[ -n "$configured_mirror" && "$effective_registry" != "https://registry.npmjs.org" && "$effective_registry" != "https://registry.npmjs.org/" ]]; then
            printf '%s\\n' 'npm error audit 404 Not Found - POST https://registry.npmmirror.com/-/npm/v1/security/advisories/bulk - [NOT_IMPLEMENTED]' >&2
            exit 1
        fi
        if [[ "\${FAKE_NPM_REPORT_VULNERABILITY:-}" == true || ( "\${FAKE_BRIDGE_REPORT_VULNERABILITY:-}" == true && " $* " == *"/environment/localagent-bridge audit "* ) ]]; then
            printf '%s\\n' '{"auditReportVersion":2,"vulnerabilities":{"browserslist":{"name":"browserslist","severity":"high"}}}'
            exit 1
        fi
        printf '%s\\n' '{"auditReportVersion":2,"vulnerabilities":{}}'
        ;;
    *)
        exit 3
        ;;
esac
`,
    )
    chmodSync(path.join(bin, 'npm'), 0o755)

    return {
        root,
        javaHome,
        env: {
            ...process.env,
            PATH: `${bin}${path.delimiter}${process.env.PATH ?? ''}`,
            JAVA_HOME_21: javaHome,
            JAVA_HOME: javaHome,
        },
    }
}

function createFakeDockerToolchain() {
    const root = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-supply-chain-docker-test-'))
    const bin = path.join(root, 'bin')
    const callsFile = path.join(root, 'docker-calls.txt')
    mkdirSync(bin, { recursive: true })

    writeFileSync(
        path.join(bin, 'docker'),
        `#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$*" >>"\${FAKE_DOCKER_CALLS_FILE}"

case "\${1:-}" in
    build)
        id=${appId}
        if [[ "$*" == *daemon.Dockerfile* ]]; then id=${daemonId}; fi
        while (( $# > 0 )); do
            if [[ "$1" == --iidfile ]]; then
                printf '%s' "$id" >"$2"
                break
            fi
            shift
        done
        exit 0
        ;;
    image)
        if [[ "\${2:-}" != inspect ]]; then
            exit 2
        fi
        format=
        previous=
        for arg in "$@"; do
            if [[ "$previous" == --format ]]; then
                format="$arg"
            fi
            previous="$arg"
        done
        image="\${@: -1}"
        if [[ "$format" == "{{.Id}}" ]]; then
            # Another build has already moved both tags.
            case "$image" in
                ${appId}|${daemonId}) echo "$image" ;;
                *) echo 'sha256:${'9'.repeat(64)}' ;;
            esac
        elif [[ "$image" == ${daemonId} ]]; then
            printf '%s\\n' 'kk-cli@sha256:4444444444444444444444444444444444444444444444444444444444444444'
        else
            printf '%s\\n' 'kk-studio-app@sha256:3333333333333333333333333333333333333333333333333333333333333333'
        fi
        exit 0
        ;;
    run)
        version=false
        smoke=false
        probe=false
        for arg in "$@"; do
            if [[ "$arg" == version ]]; then
                version=true
            fi
            if [[ "$arg" == /bin/sh || "$arg" == /bin/bash ]]; then
                smoke=true
            fi
            if [[ "$arg" == --input-type=module ]]; then
                probe=true
            fi
        done
        if [[ "$version" == true ]]; then
            printf '%s\\n' '{"Version":"0.74.0"}'
        elif [[ "$probe" == true ]]; then
            cat >"\${FAKE_DOCKER_PROBE_STDIN_FILE}"
            case "\${FAKE_DOCKER_PROBE_MODE:-valid}" in
                empty) exit 0 ;;
                invalid) printf '%s\\n' 'not json' ;;
                incomplete) printf '%s\\n' '{"status":"ASSERTIONS_SATISFIED"}' ;;
                nonzero)
                    cat "\${FAKE_DOCKER_PROBE_FIXTURE}"
                    printf '%s\\n' 'simulated probe failure' >&2
                    exit 19
                    ;;
                *) cat "\${FAKE_DOCKER_PROBE_FIXTURE}" ;;
            esac
        elif [[ "$smoke" == true ]]; then
            smoke_failure="\${FAKE_DOCKER_SMOKE_FAILURE:-}"
            if [[ "$smoke_failure" == true || "$smoke_failure" == all ]] || \
                [[ -n "$smoke_failure" && "$*" == *"$smoke_failure"* ]]; then
                printf '%s\\n' 'simulated image smoke failure' >&2
                exit 17
            fi
            if [[ -n "\${HTTP_PROXY:-}" ]]; then
                printf 'proxy=%s\\n' "\$HTTP_PROXY"
            fi
            printf '%s\\n' \
                'uid=10001 user=kkdaemon' \
                'v22.23.3' \
                '11.21.0' \
                '/usr/bin/bash' \
                '/usr/bin/git' \
                'package-lock.json contains lodash@4.17.21'
        elif [[ "\${FAKE_DOCKER_REPORT_VULNERABILITY:-false}" == true ]]; then
            printf '%s\\n' '{"SchemaVersion":2,"ArtifactName":"fake-image","Results":[{"Target":"ubuntu","Vulnerabilities":[{"VulnerabilityID":"CVE-2099-0002","PkgName":"fake-package","Severity":"HIGH","FixedVersion":"1.2.3"}]}]}'
        elif [[ "\${FAKE_DOCKER_REPORT_UNFIXED:-false}" == true ]]; then
            printf '%s\\n' '{"SchemaVersion":2,"ArtifactName":"fake-image","Results":[{"Target":"npm","Vulnerabilities":[{"VulnerabilityID":"CVE-2026-93748","PkgName":"http-cache-semantics","Severity":"HIGH"}]}]}'
        else
            printf '{"SchemaVersion":2,"ArtifactName":"%s","Results":[]}\\n' "\${@: -1}"
        fi
        exit 0
        ;;
    *)
        exit 2
        ;;
esac
`,
    )
    chmodSync(path.join(bin, 'docker'), 0o755)

    return {
        root,
        callsFile,
        env: {
            ...process.env,
            PATH: `${bin}${path.delimiter}${process.env.PATH ?? ''}`,
            FAKE_DOCKER_CALLS_FILE: callsFile,
            FAKE_DOCKER_PROBE_STDIN_FILE: path.join(root, 'probe-stdin.mjs'),
            FAKE_DOCKER_PROBE_FIXTURE: path.join(path.dirname(SCRIPT), 'tests/npm-cache-probe.fixture.json'),
        },
    }
}

function runScript(args, environment = {}) {
    return spawnSync('bash', [SCRIPT, ...args], {
        cwd: REPOSITORY_ROOT,
        env: { ...environment },
        encoding: 'utf8',
    })
}

function listRunDirectories(reportRoot) {
    return readdirSync(reportRoot, { withFileTypes: true })
        .filter(entry => entry.isDirectory() && entry.name !== 'latest' && !entry.name.startsWith('.'))
        .map(entry => entry.name)
}

/**
 * 收集仓库内全部 Maven POM。跳过非 Maven 面（`.git`、`.workspace`、`node_modules`、`target`）
 * 与由 npm 管理的 `frontend`，避免并行 worktree、构建产物或前端目录干扰平台依赖判断。
 */
function listRepositoryPoms() {
    const poms = []
    const skippedDirectories = new Set(['.git', '.workspace', 'node_modules', 'target', 'client'])
    const walk = (directory) => {
        for (const entry of readdirSync(directory, { withFileTypes: true })) {
            if (entry.isDirectory()) {
                if (!skippedDirectories.has(entry.name)) {
                    walk(path.join(directory, entry.name))
                }
            } else if (entry.name === 'pom.xml') {
                poms.push(path.join(directory, entry.name))
            }
        }
    }
    walk(REPOSITORY_ROOT)
    return poms
}

test('rejects missing, unknown, and extra command parameters', () => {
    // Intent: malformed invocations must stop before creating an online scan or report.
    for (const args of [[], ['unknown'], ['sbom', 'extra']]) {
        const result = runScript(args)
        assert.equal(result.status, 2, `${args.join(' ')}: ${result.stderr}`)
    }
})

test('keeps online plugins inside the explicitly activated root-only profile', () => {
    // Intent: ordinary `mvn verify` must not resolve or execute online vulnerability plugins.
    const pom = readFileSync(POM, 'utf8')
    const profileStart = pom.indexOf('<profiles>')
    const profileEnd = pom.indexOf('</profiles>')
    assert.notEqual(profileStart, -1)
    assert.notEqual(profileEnd, -1)
    assert.doesNotMatch(pom.slice(0, profileStart), /cyclonedx-maven-plugin|dependency-check-maven/)

    const profile = pom.slice(profileStart, profileEnd)
    assert.match(profile, /<id>supply-chain<\/id>/)
    assert.match(profile, /<inherited>false<\/inherited>/g)
    assert.match(profile, /<phase>package<\/phase>[\s\S]*<goal>makeAggregateBom<\/goal>/)
    assert.match(profile, /<phase>verify<\/phase>[\s\S]*<goal>aggregate<\/goal>/)
})

test('centralizes security revisions without downgrading the Boot platform', () => {
    // Intent: only the root dependencyManagement may override Boot's supported Netty 4.2;
    // Jetty 12 is the embedded server.
    // Classpath regression tests separately verify the actual resolved revisions, not just these declarations.
    const pom = readFileSync(POM, 'utf8')
    const bootVersion = /<spring-boot\.version>(\d+)\.\d+/.exec(pom)?.[1]
    assert.equal(bootVersion, '4', 'Boot 4 is the platform owner that manages Jetty 12 / Netty 4.2')
    assert.match(
        pom,
        /<artifactId>spring-boot-dependencies<\/artifactId>[\s\S]*<scope>import<\/scope>/,
    )
    assert.match(pom, /<netty\.version>4\.2\.18\.Final<\/netty\.version>/)
    const managementStart = pom.indexOf('<dependencyManagement>')
    const managementEnd = pom.indexOf('</dependencyManagement>')
    const management = pom.slice(managementStart, managementEnd)
    const bootImport = management.indexOf('<artifactId>spring-boot-dependencies</artifactId>')
    for (const [group, artifact, version] of [
        ['io.netty', 'netty-bom', 'netty'],
        ['org.jetbrains.kotlin', 'kotlin-bom', 'kotlin'],
        ['com.fasterxml.jackson', 'jackson-bom', 'jackson'],
        ['tools.jackson', 'jackson-bom', 'jackson3'],
    ]) {
        const declaration = `<groupId>${group}</groupId>`
        const index = management.indexOf(declaration)
        assert.ok(index >= 0 && index < bootImport, `${group}:${artifact} must precede Boot`)
        assert.match(management.slice(index), new RegExp(
            `<artifactId>${artifact}</artifactId>\\s*<version>\\$\\{${version}\\.version\\}</version>\\s*<type>pom</type>\\s*<scope>import</scope>`,
        ))
    }

    const poms = listRepositoryPoms()
    assert.ok(poms.length >= 8, `expected the Maven module POMs, found ${poms.length}`)
    for (const pomFile of poms) {
        const relativePath = path.relative(REPOSITORY_ROOT, pomFile)
        const content = readFileSync(pomFile, 'utf8')
        if (pomFile !== POM) {
            assert.doesNotMatch(content, /<tomcat\.version>|<netty\.version>|<jetty\.version>/,
                `${relativePath} must inherit the centralized security revisions`)
        }
        for (const dependency of content.matchAll(/<dependency>[\s\S]*?<\/dependency>/gu)) {
            const block = dependency[0]
            const withoutExclusions = block.replace(/<exclusions>[\s\S]*?<\/exclusions>/gu, '')
            assert.doesNotMatch(
                withoutExclusions,
                /<groupId>org\.apache\.tomcat(?:\.embed)?<\/groupId>/,
                `${relativePath} must not declare Tomcat dependencies: ${block}`,
            )
            if (!/io\.netty/.test(block)) {
                continue
            }
            const index = dependency.index
            if (pomFile === POM && index > managementStart && index < managementEnd) {
                assert.match(block, /<artifactId>netty-bom<\/artifactId>/)
                assert.match(block, /<version>\$\{netty\.version\}<\/version>/)
                continue
            }
            assert.doesNotMatch(
                block,
                /<version>/,
                `${relativePath} must inherit the centralized Netty version: ${block}`,
            )
        }
    }
})

test('locks tool versions, policy thresholds, and secret indirection', () => {
    // Intent: policy changes must be reviewable as a small static diff and keys must stay out of POM/CLI text.
    const pom = readFileSync(POM, 'utf8')
    const platformPom = readFileSync(PLATFORM_POM, 'utf8')
    const webPom = readFileSync(WEB_POM, 'utf8')
    const script = SUPPLY_CHAIN_SOURCES
    assert.match(pom, /<spring-boot\.version>4\.0\.8<\/spring-boot\.version>/)
    assert.match(pom, /<jackson\.version>2\.22\.3<\/jackson\.version>/)
    assert.match(pom, /<jackson3\.version>3\.1\.7<\/jackson3\.version>/)
    assert.match(pom, /<log4j\.version>2\.26\.1<\/log4j\.version>/)
    assert.match(pom, /<postgresql\.version>42\.7\.13<\/postgresql\.version>/)
    assert.match(pom, /<kotlin\.version>2\.4\.20<\/kotlin\.version>/)
    assert.match(pom, /<httpclient5\.version>5\.6\.4<\/httpclient5\.version>/)
    assert.match(pom, /<httpcore5\.version>5\.4\.4<\/httpcore5\.version>/)
    assert.match(
        pom,
        /<artifactId>spring-boot-dependencies<\/artifactId>[\s\S]*<version>\$\{spring-boot\.version\}<\/version>[\s\S]*<scope>import<\/scope>/,
    )
    assert.match(
        pom,
        /<artifactId>jackson-bom<\/artifactId>[\s\S]*<version>\$\{jackson\.version\}<\/version>[\s\S]*<scope>import<\/scope>/,
    )
    assert.match(
        pom,
        /<artifactId>log4j-bom<\/artifactId>[\s\S]*<version>\$\{log4j\.version\}<\/version>[\s\S]*<scope>import<\/scope>/,
    )
    assert.match(
        webPom,
        /<artifactId>spring-boot-maven-plugin<\/artifactId>[\s\S]*<version>\$\{spring-boot\.version\}<\/version>/,
    )
    assert.match(pom, /<artifactId>cyclonedx-maven-plugin<\/artifactId>[\s\S]*<version>2\.9\.3<\/version>/)
    assert.match(pom, /<artifactId>dependency-check-maven<\/artifactId>[\s\S]*<version>13\.0\.0<\/version>/)
    assert.match(pom, /<schemaVersion>1\.6<\/schemaVersion>/)
    assert.match(pom, /<includeTestScope>false<\/includeTestScope>/)
    assert.match(pom, /<format>HTML<\/format>[\s\S]*<format>JSON<\/format>[\s\S]*<format>SARIF<\/format>/)
    assert.match(pom, /<failBuildOnCVSS>0<\/failBuildOnCVSS>/)
    assert.match(pom, /<ossIndexAnalyzerEnabled>false<\/ossIndexAnalyzerEnabled>/)
    assert.match(script, /NPM_AUDIT_REGISTRY=https:\/\/registry\.npmjs\.org/)
    assert.match(script, /audit[\s\S]*--audit-level=low/)
    assert.match(script, /audit[\s\S]*--registry="?\$NPM_AUDIT_REGISTRY"?/)
    assert.match(script, /sbom[\s\S]*--package-lock-only/)
    assert.match(script, /all\)\s*\n\s*run_sbom\s*\n\s*run_audit\s*\n\s*run_image/)
    assert.doesNotMatch(pom, /nvdApiServerId|<nvdApiKey>|NVD_API_KEY/)

    // Zero suppressions and strict build hygiene policy assertions
    assert.equal(existsSync(SUPPRESSIONS), false)
    assert.doesNotMatch(pom, /<suppressionFile>|suppressionFile/)
    assert.match(platformPom, /<artifactId>spring-boot-starter-jdbc<\/artifactId>/)
    assert.match(
        pom,
        /<artifactId>lombok<\/artifactId>[\s\S]*?<scope>provided<\/scope>/,
    )
    assert.match(
        pom,
        /<artifactId>maven-compiler-plugin<\/artifactId>[\s\S]*?<version>3\.14\.0<\/version>[\s\S]*?<compilerArgs>[\s\S]*?<arg>-parameters<\/arg>/,
    )
    assert.match(
        pom,
        /<artifactId>maven-surefire-plugin<\/artifactId>[\s\S]*?<version>3\.5\.3<\/version>/,
    )
    assert.match(
        pom,
        /<artifactId>jacoco-maven-plugin<\/artifactId>[\s\S]*?<version>0\.8\.11<\/version>/,
    )
    assert.match(pom, /<goal>prepare-agent<\/goal>/)
    assert.match(pom, /<goal>report<\/goal>/)
    assert.match(script, /chmod 600/)
    assert.match(script, /nvdApiServerId/)
    assert.match(script, /nvdDatafeedUrl/)
    assert.match(script, /nvd\.nist\.gov\/feeds\/json\/cve\/2\.0\/nvdcve-2\.0-\{0\}\.json\.gz/)
    assert.doesNotMatch(script, /-DnvdApiKey(?:=|\s)/)
    assert.doesNotMatch(script, /echo\s+["']?\$NVD_API_KEY/)
})

test('runs sbom, audit, and image into one report for all', () => {
    // Intent: `all` is one process, one RUN_DIR and one failure list; no per-subcommand report is published separately.
    const toolchain = createFakeToolchain()
    const dockerToolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'all-reports')
    try {
        const result = runScript(['all'], {
            ...toolchain.env,
            ...dockerToolchain.env,
            PATH: [
                path.join(toolchain.root, 'bin'),
                path.join(dockerToolchain.root, 'bin'),
                process.env.PATH ?? '',
            ].join(path.delimiter),
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            HTTP_PROXY: '',
            HTTPS_PROXY: '',
            ALL_PROXY: '',
            NO_PROXY: '',
            http_proxy: '',
            https_proxy: '',
            all_proxy: '',
            no_proxy: '',
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)

        const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
        assert.equal(summary.mode, 'all')
        assert.equal(summary.status, 'PASS')
        assert.deepEqual(summary.checks.map(check => check.name), [
            'backend-sbom',
            'frontend-sbom',
            'npm-audit',
            'bridge-npm-audit',
            'maven-dependency-check',
            'app-image-build',
            'app-image-smoke',
            'app-image-scan',
            'daemon-image-build',
            'daemon-image-smoke',
            'daemon-image-scan',
        ])
        for (const check of summary.checks) {
            assert.equal(check.status, 'PASS', check.name)
        }
        assert.equal(existsSync(path.join(reportRoot, 'latest/backend-sbom/bom.json')), true)
        assert.equal(existsSync(path.join(reportRoot, 'latest/image/app.json')), true)
        const summaryMarkdown = readFileSync(path.join(reportRoot, 'latest/summary.md'), 'utf8')
        assert.match(summaryMarkdown, /All requested checks completed successfully/)
        assert.doesNotMatch(summaryMarkdown, /fixable HIGH\/CRITICAL/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
        rmSync(dockerToolchain.root, { recursive: true, force: true })
    }
})

test('requires Docker before all or image but not sbom', t => {
    const { root, env } = createFakeToolchain()
    t.after(() => rmSync(root, { recursive: true, force: true }))
    const bin = path.join(root, 'bin')
    for (const cmd of ['bash', 'dirname', 'env', 'mkdir', 'date', 'cat', 'cp', 'mv', 'rm', 'mktemp']) {
        const dir = process.env.PATH.split(path.delimiter).find(p => existsSync(path.join(p, cmd)))
        symlinkSync(path.join(dir, cmd), path.join(bin, cmd))
    }
    symlinkSync(process.execPath, path.join(bin, 'node'))
    env.PATH = bin
    env.SUPPLY_CHAIN_REPORT_ROOT = path.join(root, 'reports')
    env.FAKE_MVN_ARGS_FILE = path.join(root, 'mvn')
    env.FAKE_NPM_ARGS_FILE = path.join(root, 'npm')
    for (const mode of ['image', 'all']) {
        const result = runScript([mode], env)
        assert.equal(existsSync(env.FAKE_MVN_ARGS_FILE), false, `${mode} started Maven`)
        assert.equal(existsSync(env.FAKE_NPM_ARGS_FILE), false, `${mode} started npm`)
        assert.equal(result.status, 2)
        assert.match(result.stderr, /missing command: docker/)
    }
    const result = runScript(['sbom'], env)
    assert.equal(result.status, 0, result.stderr)
})

test('keeps latest when LATEST_RUN.txt is a directory', t => {
    const { root, env } = createFakeToolchain()
    t.after(() => rmSync(root, { recursive: true, force: true }))
    const reports = path.join(root, 'reports')
    env.SUPPLY_CHAIN_REPORT_ROOT = reports
    mkdirSync(path.join(reports, 'latest'), { recursive: true })
    writeFileSync(path.join(reports, 'latest/summary.md'), 'previous')
    mkdirSync(path.join(reports, 'LATEST_RUN.txt'))

    assert.equal(runScript(['sbom'], env).status, 1)
    const [run] = listRunDirectories(reports).filter(name => name !== 'LATEST_RUN.txt')
    const summary = JSON.parse(readFileSync(path.join(reports, run, 'summary.json'), 'utf8'))
    assert.equal(summary.status, 'FAIL')
    assert.match(summary.failures.join(), /could not update the latest/)
    assert.deepEqual(readdirSync(path.join(reports, 'LATEST_RUN.txt')), [])
    assert.equal(readFileSync(path.join(reports, 'latest/summary.md'), 'utf8'), 'previous')
    assert.deepEqual(readdirSync(reports).sort(), [run, 'LATEST_RUN.txt', 'latest'].sort())
})

test('keeps latest and pointer on partial copy failure', t => {
    const { root, env } = createFakeToolchain()
    t.after(() => rmSync(root, { recursive: true, force: true }))
    const reports = path.join(root, 'reports')
    env.SUPPLY_CHAIN_REPORT_ROOT = reports
    mkdirSync(path.join(reports, 'latest'), { recursive: true })
    writeFileSync(path.join(reports, 'latest/summary.md'), 'previous')
    writeFileSync(path.join(reports, 'LATEST_RUN.txt'), 'old-run')
    writeFileSync(path.join(root, 'bin/cp'), `#!/usr/bin/env bash
mkdir -p "\${@: -1}"
echo partial >"\${@: -1}/summary.md"
exit 1
`, { mode: 0o755 })
    assert.equal(runScript(['sbom'], env).status, 1)
    const [run] = listRunDirectories(reports)
    const summary = JSON.parse(readFileSync(path.join(reports, run, 'summary.json'), 'utf8'))
    assert.equal(summary.status, 'FAIL')
    assert.match(summary.failures.join(), /could not update the latest/)
    assert.equal(readFileSync(path.join(reports, 'LATEST_RUN.txt'), 'utf8'), 'old-run')
    assert.deepEqual(readdirSync(reports).sort(), [run, 'LATEST_RUN.txt', 'latest'].sort())
    assert.equal(readFileSync(path.join(reports, 'latest/summary.md'), 'utf8'), 'previous')
})

for (const [side, invalid] of [
    ['backend', { bomFormat: 'other' }],
    ['frontend', { specVersion: undefined }],
    ['backend', { version: 0 }],
    ['frontend', { components: {} }],
]) {
    test(`rejects invalid ${side} SBOM ${Object.keys(invalid)}`, t => {
        const { root, env } = createFakeToolchain()
        t.after(() => rmSync(root, { recursive: true, force: true }))
        env.SUPPLY_CHAIN_REPORT_ROOT = path.join(root, 'reports')
        env[`FAKE_${side.toUpperCase()}_BOM`] = JSON.stringify({ ...JSON.parse(validBom), ...invalid })
        assert.equal(runScript(['sbom'], env).status, 1)
        const summary = JSON.parse(readFileSync(path.join(root, 'reports/latest/summary.json'), 'utf8'))
        assert.equal(summary.status, 'FAIL')
        for (const project of ['backend', 'frontend']) {
            assert.equal(summary.checks.find(c => c.name === `${project}-sbom`).status,
                project === side ? 'FAIL' : 'PASS')
        }
    })
}

test('honors a custom report root and publishes timestamped and latest reports', () => {
    // Intent: callers must be able to isolate reports while retaining the repository's latest-report workflow.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'custom-reports')
    try {
        const result = runScript(['sbom'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)

        const runs = listRunDirectories(reportRoot)
        assert.equal(runs.length, 1)
        assert.match(runs[0], /^\d{8}T\d{6}Z-\d+$/)
        assert.equal(readFileSync(path.join(reportRoot, 'LATEST_RUN.txt'), 'utf8').trim(), path.join(reportRoot, runs[0]))

        const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
        assert.equal(summary.status, 'PASS')
        assert.equal(summary.mode, 'sbom')
        assert.deepEqual(summary.checks.filter(check => check.status !== 'SKIPPED').map(check => [check.name, check.status]), [
            ['backend-sbom', 'PASS'],
            ['frontend-sbom', 'PASS'],
        ])
        const summaryMarkdown = readFileSync(path.join(reportRoot, 'latest/summary.md'), 'utf8')
        assert.match(summaryMarkdown, /backend and frontend CycloneDX reports are non-empty/i)
        assert.doesNotMatch(summaryMarkdown, /Dependency-Check JSON contains zero/)
        assert.doesNotMatch(summaryMarkdown, /image functional smokes passed/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('uses the official NVD feed without a server id when no key is set', () => {
    // Intent: the no-key path must not inherit a missing Maven server credential.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'feed-reports')
    const argsFile = path.join(toolchain.root, 'maven-args.txt')
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_MVN_ARGS_FILE: argsFile,
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
        const args = readFileSync(argsFile, 'utf8').split('\n').filter(Boolean)
        assert.equal(args.includes(NVD_DATAFEED_ARGUMENT), true)
        assert.equal(args.some(arg => arg.includes('nvdApiServerId')), false)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('pins npm audit to the official registry and ignores configured developer mirrors', () => {
    // Intent: developer or CI mirror configuration must not redirect the security audit to unsupported endpoints.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'npm-mirror-reports')
    const npmArgsFile = path.join(toolchain.root, 'npm-args.txt')
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_NPM_ARGS_FILE: npmArgsFile,
            npm_config_registry: 'https://registry.npmmirror.com/',
            NPM_CONFIG_REGISTRY: 'https://registry.npmmirror.com/',
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
        const args = readFileSync(npmArgsFile, 'utf8').split('\n').filter(Boolean)
        assert.equal(args.filter(arg => arg === 'audit').length, 2)
        assert.equal(args.includes(path.join(REPOSITORY_ROOT, 'client/web')), true)
        assert.equal(args.includes(path.join(REPOSITORY_ROOT, 'environment/localagent-bridge')), true)
        assert.equal(args.includes(`--registry=${NPM_AUDIT_REGISTRY}`), true)
        assert.equal(args.includes('--audit-level=low'), true)
        assert.equal(args.includes('--json'), true)
        assert.equal(args.some(arg => arg.startsWith('--omit')), false)

        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'PASS')
        assert.equal(summary.checks.find(check => check.name === 'npm-audit').status, 'PASS')
        const bridge = summary.checks.find(check => check.name === 'bridge-npm-audit')
        assert.equal(bridge.status, 'PASS')
        assert.equal(bridge.artifact, 'bridge-audit/audit.json')
        assert.equal(bridge.log, 'logs/bridge-npm-audit.log')
        assert.equal(existsSync(path.join(reportRoot, 'latest', bridge.artifact)), true)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('fails closed when npm audit reports a vulnerability', () => {
    // Intent: frontend audit findings must fail closed and record a failure in summary.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'npm-vulnerability-reports')
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_NPM_REPORT_VULNERABILITY: 'true',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'FAIL')
        assert.equal(summary.checks.find(check => check.name === 'npm-audit').status, 'FAIL')
        assert.match(summary.failures.join('\n'), /npm audit found vulnerabilities/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('fails closed on bridge findings independently of a clean frontend audit', () => {
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'bridge-reports')
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_BRIDGE_REPORT_VULNERABILITY: 'true',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
        const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
        assert.equal(summary.status, 'FAIL')
        assert.equal(summary.checks.find(check => check.name === 'npm-audit').status, 'PASS')
        assert.equal(summary.checks.find(check => check.name === 'bridge-npm-audit').status, 'FAIL')
        assert.match(summary.failures.join('\n'), /localagent-bridge npm audit found vulnerabilities/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('fails closed when a successful Maven scan reports a vulnerability', () => {
    // Intent: a zero Maven exit code must not turn a report containing findings into PASS.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'vulnerability-reports')
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_MVN_REPORT_VULNERABILITY: 'true',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'FAIL')
        assert.equal(
            summary.checks.find(check => check.name === 'maven-dependency-check').status,
            'FAIL',
        )
        assert.match(summary.failures.join('\n'), /non-suppressed vulnerabilities/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('does not expose an NVD key while using the protected settings path', () => {
    // Intent: a provided key may authenticate the scan, but it must not enter CLI arguments, logs, or reports.
    const toolchain = createFakeToolchain()
    const reportRoot = path.join(toolchain.root, 'key-reports')
    const argsFile = path.join(toolchain.root, 'maven-args.txt')
    const secret = 'test-nvd-key-must-not-leak'
    try {
        const result = runScript(['audit'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            NVD_API_KEY: secret,
            FAKE_MVN_ARGS_FILE: argsFile,
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
        assert.equal(result.stdout.includes(secret), false)
        assert.equal(result.stderr.includes(secret), false)
        const args = readFileSync(argsFile, 'utf8').split('\n').filter(Boolean)
        assert.equal(args.includes('-DnvdApiServerId=kk-studio-supply-chain-nvd'), true)
        assert.equal(args.includes('-s'), true)
        assert.equal(args.some(arg => arg.includes(secret)), false)

        const files = []
        const visit = directory => {
            for (const entry of readdirSync(directory, { withFileTypes: true })) {
                const target = path.join(directory, entry.name)
                if (entry.isDirectory()) {
                    visit(target)
                } else {
                    files.push(target)
                }
            }
        }
        visit(reportRoot)
        assert.equal(files.some(file => readFileSync(file, 'utf8').includes(secret)), false)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})
test('builds both current images and constructs a pinned proxy-aware Trivy scan', () => {
    // Intent: the image gate must build source images, pin the scanner and keep loopback proxy values out of scanner argv.
    const toolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'image-reports')
    const appImage = 'example/kk-studio-app:test'
    const daemonImage = 'example/kk-cli:test'
    try {
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            SUPPLY_CHAIN_APP_IMAGE: appImage,
            SUPPLY_CHAIN_DAEMON_IMAGE: daemonImage,
            HTTP_PROXY: 'http://127.0.0.1:7890',
            HTTPS_PROXY: '',
            ALL_PROXY: '',
            NO_PROXY: 'localhost,127.0.0.1',
            http_proxy: '',
            https_proxy: '',
            all_proxy: '',
            no_proxy: '',
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
        assert.doesNotMatch(result.stdout, /127\.0\.0\.1:7890/)
        assert.doesNotMatch(result.stderr, /127\.0\.0\.1:7890/)
        const summaryMarkdown = readFileSync(path.join(reportRoot, 'latest/summary.md'), 'utf8')
        assert.match(summaryMarkdown, /requested image checks completed/i)
        assert.doesNotMatch(summaryMarkdown, /Dependency-Check JSON contains zero/)

        const calls = readFileSync(toolchain.callsFile, 'utf8')
        assert.match(calls, /build .*deploy\/local\/Dockerfile/)
        assert.match(calls, /build .*deploy\/reliability\/daemon\.Dockerfile/)
        assert.match(calls, new RegExp(`--tag ${appImage}`))
        assert.match(calls, new RegExp(`--tag ${daemonImage}`))
        assert.doesNotMatch(calls, /docker push| push /)
        assert.match(calls, /--entrypoint \/bin\/sh/)
        assert.match(calls, /--entrypoint \/bin\/bash/)
        assert.match(calls, /test "\$uid" -ne 0/)
        assert.match(calls, /java -version/)
        assert.match(calls, /node --version/)
        assert.match(calls, /npm --version/)
        assert.match(calls, /command -v ffmpeg/)
        assert.match(calls, /command -v ffprobe/)
        assert.match(calls, /kk-studio-heif-probe --help/)
        assert.match(calls, /command -v curl/)
        assert.match(calls, /command -v bash/)
        assert.match(calls, /command -v git/)
        assert.match(
            calls,
            /npm install --package-lock-only --ignore-scripts --no-audit --no-fund lodash@4\.17\.21/,
        )
        assert.equal(
            calls.indexOf('--entrypoint /bin/bash') <
                calls.indexOf('aquasec/trivy@sha256:'),
            true,
        )

        const runCalls = calls
            .split('\n')
            .filter(line => line.startsWith('run '))
            .join('\n')
        assert.match(
            runCalls,
            /aquasec\/trivy@sha256:62b1e65e8869bc4b4c6aa4fa2b21595256c7c2f6018a9d9ad61caf87187c1969/,
        )
        assert.match(runCalls, /public\.ecr\.aws\/aquasecurity\/trivy-db:2/)
        assert.match(runCalls, /public\.ecr\.aws\/aquasecurity\/trivy-java-db:1/)
        assert.match(runCalls, /--volume \/var\/run\/docker\.sock:\/var\/run\/docker\.sock/)
        assert.match(runCalls, /--volume kk-studio-trivy-cache:\/root\/\.cache\/trivy/)
        assert.match(runCalls, /--network host/)
        assert.match(runCalls, /--env HTTP_PROXY/)
        assert.doesNotMatch(runCalls, /127\.0\.0\.1:7890/)
        assert.match(runCalls, /--scanners vuln/)
        assert.doesNotMatch(runCalls, /--ignore-unfixed/)

        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'PASS')
        assert.equal(summary.checks.find(check => check.name === 'app-image-smoke').status, 'PASS')
        assert.equal(
            summary.checks.find(check => check.name === 'daemon-image-smoke').status,
            'PASS',
        )
        assert.equal(summary.checks.find(check => check.name === 'app-image-scan').status, 'PASS')
        assert.equal(
            summary.checks.find(check => check.name === 'daemon-image-scan').status,
            'PASS',
        )
        const appScan = summary.checks.find(check => check.name === 'app-image-scan')
        assert.equal(appScan.image, appImage)
        for (const [name, shell, id] of [['app', 'sh', appId], ['daemon', 'bash', daemonId]]) {
            assert.equal(summary.checks.find(check => check.name === `${name}-image-scan`).imageId, id)
            assert.ok(runCalls.includes(`--entrypoint /bin/${shell} ${id} -ceu`))
            assert.ok(runCalls.includes(`--severity HIGH,CRITICAL ${id}`))
            const report = readFileSync(path.join(reportRoot, `latest/image/${name}.json`), 'utf8')
            assert.equal(JSON.parse(report).ArtifactName, id, `${name} scan target`)
        }
        assert.match(appScan.imageDigest, /@sha256:/)
        assert.equal(appScan.scannerVersion, '0.74.0')
        assert.equal(appScan.scannerVersionStatus, 'PASS')
        assert.equal(existsSync(path.join(reportRoot, 'latest/image/app.json')), true)
        assert.equal(existsSync(path.join(reportRoot, 'latest/image/daemon.json')), true)
        assert.equal(
            existsSync(path.join(reportRoot, 'latest/logs/app-image-smoke.log')),
            true,
        )
        assert.equal(
            existsSync(path.join(reportRoot, 'latest/logs/daemon-image-smoke.log')),
            true,
        )
        for (const smokeLog of ['app-image-smoke.log', 'daemon-image-smoke.log']) {
            const content = readFileSync(path.join(reportRoot, 'latest/logs', smokeLog), 'utf8')
            assert.doesNotMatch(content, /127\.0\.0\.1:7890/)
            assert.match(content, /\[redacted-proxy\]/)
        }
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('fails closed when the daemon smoke fails even though Trivy exits zero', () => {
    // Intent: runtime contract failures must block the image gate independently of a clean vulnerability report.
    const toolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'smoke-failure-reports')
    try {
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_DOCKER_SMOKE_FAILURE: daemonId,
            HTTP_PROXY: '',
            HTTPS_PROXY: '',
            ALL_PROXY: '',
            NO_PROXY: '',
            http_proxy: '',
            https_proxy: '',
            all_proxy: '',
            no_proxy: '',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)

        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'FAIL')
        assert.equal(summary.checks.find(check => check.name === 'app-image-smoke').status, 'PASS')
        assert.equal(
            summary.checks.find(check => check.name === 'daemon-image-smoke').status,
            'FAIL',
        )
        assert.equal(summary.checks.find(check => check.name === 'app-image-scan').status, 'PASS')
        assert.equal(
            summary.checks.find(check => check.name === 'daemon-image-scan').status,
            'PASS',
        )
        assert.match(summary.failures.join('\n'), /daemon image smoke failed/)
        assert.match(
            readFileSync(path.join(reportRoot, 'latest/logs/daemon-image-smoke.log'), 'utf8'),
            /simulated image smoke failure/,
        )
        // Intent: a failed prerequisite must not run the independent cache probe.
        assert.equal(existsSync(toolchain.env.FAKE_DOCKER_PROBE_STDIN_FILE), false)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('uses the named Trivy cache in offline mode when requested', () => {
    // Intent: an existing cache must be usable without silently attempting a database update or network access.
    const toolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'offline-reports')
    try {
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            TRIVY_SKIP_DB_UPDATE: 'true',
            HTTP_PROXY: '',
            HTTPS_PROXY: '',
            ALL_PROXY: '',
            NO_PROXY: '',
            http_proxy: '',
            https_proxy: '',
            all_proxy: '',
            no_proxy: '',
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)

        const runCalls = readFileSync(toolchain.callsFile, 'utf8')
            .split('\n')
            .filter(line => line.startsWith('run '))
            .join('\n')
        assert.match(runCalls, /--volume kk-studio-trivy-cache:\/root\/\.cache\/trivy/)
        assert.match(runCalls, /--skip-db-update --skip-java-db-update --offline-scan/)
        assert.doesNotMatch(runCalls, /--network host/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('fails closed when Trivy exits zero but its JSON has a fixable vulnerability', () => {
    // Intent: the report parser is a second independent gate and must reject findings even when the tool exit code is zero.
    const toolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'vulnerability-image-reports')
    try {
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_DOCKER_REPORT_VULNERABILITY: 'true',
            HTTP_PROXY: '',
            HTTPS_PROXY: '',
            ALL_PROXY: '',
            NO_PROXY: '',
            http_proxy: '',
            https_proxy: '',
            all_proxy: '',
            no_proxy: '',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)

        const summary = JSON.parse(
            readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'),
        )
        assert.equal(summary.status, 'FAIL')
        assert.equal(
            summary.checks.find(check => check.name === 'app-image-scan').status,
            'FAIL',
        )
        assert.match(summary.failures.join('\n'), /HIGH\/CRITICAL vulnerabilities/)
        assert.equal(existsSync(path.join(reportRoot, 'latest/image/app.json')), true)
        assert.equal(existsSync(path.join(reportRoot, 'latest/image/daemon.json')), true)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('keeps runtime apt upgrade before install in both image Dockerfiles', () => {
    // Intent: every runtime build must absorb the base distribution's security updates before adding
    // runtime packages, and must not leave apt lists behind.
    for (const dockerfile of [
        path.join(REPOSITORY_ROOT, 'deploy/local/Dockerfile'),
        path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon.Dockerfile'),
    ]) {
        const source = readFileSync(dockerfile, 'utf8')
        // Runtime stages can be followed by artifact-only stages, so locate the stage that upgrades
        // the runtime base instead of assuming it is the last FROM block.
        const runtime = source.split(/\n(?=FROM )/).find((stage) => stage.includes('apt-get upgrade --yes'))
        assert.ok(runtime, dockerfile)
        const updateIndex = runtime.indexOf('apt-get update')
        const upgradeIndex = runtime.indexOf('DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes')
        const installIndex = runtime.indexOf('apt-get install')
        assert.notEqual(updateIndex, -1, dockerfile)
        assert.notEqual(upgradeIndex, -1, dockerfile)
        assert.notEqual(installIndex, -1, dockerfile)
        assert.equal(upgradeIndex > updateIndex, true, dockerfile)
        assert.equal(upgradeIndex < installIndex, true, dockerfile)
        assert.match(runtime, /apt-get clean/)
        assert.match(runtime, /rm -rf \/var\/lib\/apt\/lists\/\*/)
    }
})

test('supports explicit Trivy networks without exposing proxy credentials', () => {
    // Intent: explicit networks override automatic selection for version and both scans, not image builds.
    for (const network of ['host', 'bridge', 'none', 'quality_net-1.2']) {
        const toolchain = createFakeDockerToolchain()
        try {
            const result = runScript(['image'], {
                ...toolchain.env,
                SUPPLY_CHAIN_REPORT_ROOT: path.join(toolchain.root, 'reports'),
                SUPPLY_CHAIN_TRIVY_NETWORK: network,
                HTTP_PROXY: network === 'host'
                    ? 'http://user:secret@proxy.example:7890'
                    : 'http://user:secret@127.0.0.1:7890',
            })
            assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
            const calls = readFileSync(toolchain.callsFile, 'utf8')
            const scans = calls.split('\n').filter(line => line.includes('aquasec/trivy@'))
            assert.equal(scans.length, 3)
            for (const scan of scans) {
                assert.ok(scan.includes(`--network ${network} `), scan)
                assert.doesNotMatch(scan, /user:secret/)
            }
            assert.doesNotMatch(result.stdout + result.stderr, /user:secret/)
        } finally {
            rmSync(toolchain.root, { recursive: true, force: true })
        }
    }
})

test('rejects invalid Trivy networks before any build or report side effects', () => {
    // Intent: reject flags, whitespace and shell fragments without echoing untrusted values.
    for (const network of ['--privileged', 'host --env X=Y', 'host;touch /tmp/x', '$(id)', 'a\nb']) {
        const toolchain = createFakeDockerToolchain()
        try {
            const reportRoot = path.join(toolchain.root, 'reports')
            const result = runScript(['image'], {
                ...toolchain.env,
                SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
                SUPPLY_CHAIN_TRIVY_NETWORK: network,
            })
            assert.equal(result.status, 2)
            assert.match(result.stderr, /must be a Docker network name\/id/)
            assert.equal(result.stderr.includes(network), false)
            assert.equal(existsSync(toolchain.callsFile), false)
            assert.equal(existsSync(reportRoot), false)
        } finally {
            rmSync(toolchain.root, { recursive: true, force: true })
        }
    }
})

test('fails closed on an unfixed HIGH vulnerability', () => {
    // Intent: an upstream package without a patch must remain a blocking finding, not a false zero.
    const toolchain = createFakeDockerToolchain()
    try {
        const reportRoot = path.join(toolchain.root, 'reports')
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            FAKE_DOCKER_REPORT_UNFIXED: 'true',
        })
        assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
        const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
        for (const name of ['app-image-scan', 'daemon-image-scan']) {
            assert.equal(summary.checks.find(check => check.name === name).status, 'FAIL')
        }
        assert.match(readFileSync(path.join(reportRoot, 'latest/logs/daemon-image-scan.log'), 'utf8'),
            /http-cache-semantics: CVE-2026-93748 \(no fixed version\)/)
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

test('pins runtime versions and only overrides vulnerable npm bundles with upstream fixes', () => {
    // Intent: keep pinned bases and non-root identities while avoiding unnecessary or private patches.
    // The daemon image ships the frozen Node 24.21.0 distribution (no JRE, one Node binary) and only
    // refreshes the npm CLI's own bundled dependencies that have same-major upstream fixes.
    const app = readFileSync(path.join(REPOSITORY_ROOT, 'deploy/local/Dockerfile'), 'utf8')
    const daemon = readFileSync(path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon.Dockerfile'), 'utf8')
    assert.match(app, /^FROM eclipse-temurin:21\.0\.12\.1_1-jre-noble AS runtime-packages$/m)
    assert.match(app, /^FROM runtime-packages AS runtime-base$/m)
    assert.match(app, /--uid 10001/)
    assert.match(daemon, /ARG NODE_IMAGE=node:24\.21\.0-bookworm-slim/)
    assert.match(daemon, /FROM \$\{NODE_IMAGE\} AS builder/)
    assert.match(daemon, /FROM debian:bookworm-slim/)
    assert.doesNotMatch(daemon, /eclipse-temurin|daemon\.jar/)
    for (const dependency of ['brace-expansion@5.0.12', 'ip-address@10.7.3', 'undici@6.28.1']) {
        assert.ok(daemon.includes(`npm pack ${dependency} `))
    }
    assert.doesNotMatch(daemon, /npm pack (tar|http-cache-semantics)@/)
    assert.match(daemon, /USER 10001:10001/)
    assert.match(runScript(['help']).stdout, /SUPPLY_CHAIN_TRIVY_NETWORK/)
})

test('injects the real probe through stdin with no network, host mounts or user environment', () => {
    // Intent: enforce the isolation contract and retain observations without granting vulnerability clearance.
    // Intent: use actual npm bundle report data to validate integration, without simulating a cache implementation.
    const toolchain = createFakeDockerToolchain()
    const reportRoot = path.join(toolchain.root, 'reports')
    try {
        const result = runScript(['image'], {
            ...toolchain.env,
            SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
            HTTP_PROXY: 'http://synthetic-user:synthetic-password@127.0.0.1:7890',
            NVD_API_KEY: 'synthetic-probe-must-not-inherit',
        })
        assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
        const calls = readFileSync(toolchain.callsFile, 'utf8')
        const probeCalls = calls.split('\n')
            .filter(line => line.startsWith('run ') && line.includes('--input-type=module'))
        assert.deepEqual(probeCalls, [
            `run --rm -i --network none --read-only --tmpfs /tmp --entrypoint node ${daemonId} --input-type=module`,
        ])
        assert.doesNotMatch(probeCalls[0], /--env|-e |--volume|-v |--mount|--user|--privileged/)
        assert.equal(readFileSync(toolchain.env.FAKE_DOCKER_PROBE_STDIN_FILE, 'utf8'),
            readFileSync(path.join(path.dirname(SCRIPT), 'npm-cache-probe.mjs'), 'utf8'))
        const bashProbe = calls.indexOf('--entrypoint /bin/bash')
        assert.ok(bashProbe >= 0 && bashProbe < calls.indexOf(probeCalls[0]),
            'the Bash probe must run before the npm cache probe')
        assert.ok(calls.indexOf(probeCalls[0]) < calls.indexOf('aquasec/trivy@'))
        const report = JSON.parse(readFileSync(path.join(reportRoot, 'latest/image/npm-cache-probe.json'), 'utf8'))
        assert.equal(report.runtime.shared, false)
        for (const id of ['auth-change-no-vary', 'no-cache-max-stale']) {
            assert.equal(report.cases.find(item => item.id === id).status, 'OBSERVED')
        }
        assert.equal(readFileSync(path.join(reportRoot, 'latest/logs/npm-cache-probe.log'), 'utf8'), '')
    } finally {
        rmSync(toolchain.root, { recursive: true, force: true })
    }
})

for (const mode of ['nonzero', 'empty', 'invalid', 'incomplete']) {
    test(`fails daemon smoke on ${mode} probe output and still runs Trivy`, () => {
        // Intent: neither a clean scan nor a zero exit with missing/invalid evidence may hide a failed probe.
        const toolchain = createFakeDockerToolchain()
        const reportRoot = path.join(toolchain.root, 'reports')
        try {
            const result = runScript(['image'], {
                ...toolchain.env,
                SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
                FAKE_DOCKER_PROBE_MODE: mode,
            })
            assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
            const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
            assert.equal(summary.status, 'FAIL')
            assert.equal(summary.checks.find(item => item.name === 'daemon-image-smoke').status, 'FAIL')
            assert.equal(summary.checks.find(item => item.name === 'app-image-smoke').status, 'PASS')
            for (const name of ['app-image-scan', 'daemon-image-scan']) {
                assert.equal(summary.checks.find(item => item.name === name).status, 'PASS')
            }
            assert.match(summary.failures.join('\n'), /daemon npm cache probe/)
            const log = readFileSync(path.join(reportRoot, 'latest/logs/npm-cache-probe.log'), 'utf8')
            if (mode === 'nonzero') {
                assert.match(log, /simulated probe failure/)
                assert.match(summary.failures.join('\n'), /exit 19/)
            } else {
                assert.ok(log.length > 0, 'report validation failure must retain diagnostics')
            }
            const calls = readFileSync(toolchain.callsFile, 'utf8')
            assert.equal(calls.split('\n').filter(line => line.includes('aquasec/trivy@')).length, 3)
        } finally {
            rmSync(toolchain.root, { recursive: true, force: true })
        }
    })
}

test('requires complete assertions but accepts either defect observation without suppressing Trivy', () => {
    // Intent: valid JSON is not enough; required boundaries fail closed, while defect observations remain non-gating.
    const variants = [
        { name: 'shared-true', mutate: report => { report.runtime.shared = true }, exit: 1 },
        { name: 'missing-case', mutate: report => { report.cases.pop() }, exit: 1 },
        { name: 'failed-control', mutate: report => { report.cases[0].status = 'FAILED' }, exit: 1 },
        { name: 'false-origin-claim', mutate: report => { report.cases[2].originHits = 1 }, exit: 1 },
        { name: 'not-observed', mutate: report => {
            for (const item of report.cases.filter(item => item.kind === 'observation')) {
                item.status = 'NOT_OBSERVED'
                item.originHits = 2
                item.source = 'B'
                item.secondBody = `SYNTHETIC_BODY_B_${item.id}`
                item.cacheStatus.second = 'updated'
            }
        }, exit: 0 },
    ]
    for (const variant of variants) {
        const toolchain = createFakeDockerToolchain()
        const reportRoot = path.join(toolchain.root, 'reports')
        try {
            const fixture = JSON.parse(readFileSync(toolchain.env.FAKE_DOCKER_PROBE_FIXTURE, 'utf8'))
            variant.mutate(fixture)
            const fixtureFile = path.join(toolchain.root, 'mutated-probe.json')
            writeFileSync(fixtureFile, JSON.stringify(fixture))
            const result = runScript(['image'], {
                ...toolchain.env,
                SUPPLY_CHAIN_REPORT_ROOT: reportRoot,
                FAKE_DOCKER_PROBE_FIXTURE: fixtureFile,
            })
            assert.equal(result.status, variant.exit, `${variant.name}: ${result.stdout}\n${result.stderr}`)
            const summary = JSON.parse(readFileSync(path.join(reportRoot, 'latest/summary.json'), 'utf8'))
            assert.equal(summary.checks.find(item => item.name === 'daemon-image-smoke').status,
                variant.exit === 0 ? 'PASS' : 'FAIL')
            assert.equal(summary.checks.find(item => item.name === 'daemon-image-scan').status, 'PASS')
        } finally {
            rmSync(toolchain.root, { recursive: true, force: true })
        }
    }
})
