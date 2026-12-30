#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../../.."
: "${JAVA_HOME:?JDK 21 is required}"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

# Keep reports in the CI diagnostics directories, but never count an earlier Maven run.
report_id=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
check_reports() {
  python3 - "$@" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

suffix, selectors = sys.argv[1:]
modules = (Path('server/web'), Path('server/platform/daemon-server'))
for selector in selectors.split(','):
    name, _, method = selector.partition('#')
    pattern = f'target/surefire-reports/TEST-*.{name}-{suffix}.xml'
    reports = [report for module in modules for report in module.glob(pattern)]
    if len(reports) != 1:
        sys.exit(f'{selector}: expected one report, found {len(reports)}')
    report = reports[0]
    try:
        suite = ET.parse(report).getroot()
    except (ET.ParseError, OSError, LookupError, ValueError):
        sys.exit(f'{selector}: invalid report')
    # Surefire 3.5.3 appends (suffix) to both the suite name and testcase classname.
    qualified = report.name.removeprefix('TEST-').removesuffix(f'-{suffix}.xml')
    expected = f'{qualified}({suffix})'
    cases = suite.findall('testcase')
    if (suite.tag != 'testsuite' or suite.get('name') != expected
            or suite.get('tests') != str(len(cases))
            or any(suite.get(key) != '0' for key in ('errors', 'failures', 'skipped'))):
        sys.exit(f'{selector}: invalid, failed or skipped suite ({len(cases)} cases)')
    count = 0
    for case in cases:
        if (case.get('classname') != expected or not case.get('name')
                or any(child.tag in ('error', 'failure', 'skipped') for child in case)):
            sys.exit(f'{selector}: invalid, failed or skipped case')
        # JUnit includes the injected parameter signature, e.g. method(Path).
        if not method or case.get('name').partition('(')[0] == method:
            count += 1
    if not count:
        sys.exit(f'{selector}: no tests executed')
    print(f'{selector}: {count} passed')
PY
}

export KK_LOCALAGENT_TEST_NODE
KK_LOCALAGENT_TEST_NODE=$(command -v node)
export LOCAL_TURN_TEST_BRIDGE_DIR="$PWD/environment/localagent-bridge"
npm --prefix environment/localagent-bridge ci --ignore-scripts --no-audit --no-fund
npm --prefix environment/localagent-bridge run build
export KK_LOCALAGENT_TEST_BUNDLE="$LOCAL_TURN_TEST_BRIDGE_DIR/dist/bridge.mjs"
export KK_LOCALAGENT_PRODUCTION_TEST=1
export IDE_MUX_TEST_PEER="$work/transport.test"
export LOCAL_TURN_TEST_PEER="$IDE_MUX_TEST_PEER"
export KK_EXECUTION_TEST_PEER="$work/cli.test"
export KK_EXECUTION_TEST_CLI="$work/kk-cli"
(cd environment && go test -c ./internal/transport -o "$IDE_MUX_TEST_PEER" && go test -c ./cmd/kk-cli -o "$KK_EXECUTION_TEST_PEER" && go build -o "$KK_EXECUTION_TEST_CLI" ./cmd/kk-cli)
(cd environment && go test -count=1 ./internal/localagent ./internal/skillstore ./internal/lsp)
execution_tests='MuxAgentTurnCrossLanguageTest,ExecutionControlInteropTest,EnvironmentExecProcessIntegrationTest#shellQueriesTheManagedLanguageServer,EnvironmentExecProcessIntegrationTest#managedComparisonPinsLiveFilesWithoutChangingEitherBranch,LocalTurnProductionChainTest,LocalJobStopProductionChainTest,LocalTurnFixtureTest,LocalTurnStartRejectionPostgresIntegrationTest,AccountRevocationNoiseReconnectPostgresIntegrationTest'
mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dtest="$execution_tests" -Dsurefire.reportNameSuffix="$report_id-execution" \
  -Dsurefire.failIfNoSpecifiedTests=false
check_reports "$report_id-execution" "$execution_tests"
# The same checksum-pinned runtime manifest is used for release packaging.
url=$(node -p 'require("./environment/runtime-manifest.json").codeServer["linux-amd64"].url')
sha=$(node -p 'require("./environment/runtime-manifest.json").codeServer["linux-amd64"].sha256')
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' "$url" -o "$work/code-server.tar.gz"
printf '%s  %s\n' "$sha" "$work/code-server.tar.gz" | sha256sum --check
mkdir "$work/code-server"
tar -xzf "$work/code-server.tar.gz" -C "$work/code-server" --strip-components=1
python3 -B scripts/dev/preview/vscode-theme/build_managed.py --staged-runtime "$work/code-server"
npm --prefix client/web ci
npm --prefix client/web exec -- playwright install chromium
npm --prefix client/web run build -- --outDir "$work/spa" --emptyOutDir
mkdir "$work/archives"
while IFS=$'\t' read -r name archive_url; do
  if [[ "$archive_url" == "$url" ]]; then
    cp "$work/code-server.tar.gz" "$work/archives/$name"
  else
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' "$archive_url" -o "$work/archives/$name"
  fi
done < <(node -e 'for (const a of Object.values(require("./environment/runtime-manifest.json").codeServer)) console.log(a.url.split("/").at(-1) + "\t" + a.url)')
node scripts/dev/lib/stage-ide-static.mjs "$PWD/server/web/target/test-classes/ide-static" "$work/archives"
# Exclude the fallback test homepage and copy the built SPA via testResources.
# Keep the test lifecycle: direct surefire:test cannot resolve reactor outputs.
test -f "$work/spa/index.html"
grep -q 'type="module"' "$work/spa/index.html"
ide_tests='ChatSpaceCollaborationAcceptanceTest,ChatSpaceDeploymentIsolationAcceptanceTest,ChatSpaceScheduleConflictAcceptanceTest,IdeOwnerHandoffCrossNodeIntegrationTest,IdeConnectionEndedCrossNodeIntegrationTest,IdeProductionChainAcceptanceTest,IdeSharedDocumentsProductionChainAcceptanceTest,IdeLeaseExpiryAcceptanceTest,IdeRecoveryControlChainTest'
mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dkk-studio.it.ide.studio-dist="$work/spa" \
  -DforkCount=2 -Dsurefire.runOrder=alphabetical \
  -Dtest="$ide_tests" -Dsurefire.reportNameSuffix="$report_id-ide" \
  -Dkk-studio.it.ide.code-server-release="$work/code-server" \
  -Dkk-studio.it.ide.node="$KK_LOCALAGENT_TEST_NODE" \
  -Dkk-studio.it.ide.lease-expiry=true \
  -Dkk-studio.it.ide.studio-ui=true \
  -Dkk-studio.it.ide.playwright-module="$PWD/client/web/node_modules/@playwright/test" \
  -Dsurefire.failIfNoSpecifiedTests=false
check_reports "$report_id-ide" "$ide_tests"
# A previous test build or the fallback homepage must not stand in for this SPA.
cmp "$work/spa/index.html" server/web/target/test-classes/static/index.html
