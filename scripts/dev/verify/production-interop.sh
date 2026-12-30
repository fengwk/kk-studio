#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../../.."
: "${JAVA_HOME:?JDK 21 is required}"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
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
(cd environment && KK_STUDIO_TEST_TS_LSP=1 go test -count=1 ./internal/localagent ./internal/skillstore ./internal/lsp)
mvn -f server/pom.xml -B -ntp -pl web -am test \
  '-Dtest=MuxAgentTurnCrossLanguageTest,ExecutionControlInteropTest,EnvironmentExecProcessIntegrationTest#shellQueriesTheManagedLanguageServer,LocalTurnProductionChainTest,LocalJobStopProductionChainTest,LocalTurnStartRejectionPostgresIntegrationTest,AccountRevocationNoiseReconnectPostgresIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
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
mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dkk-studio.it.ide.studio-dist="$work/spa" \
  -DforkCount=2 -Dsurefire.runOrder=alphabetical \
  -Dtest=ChatSpaceCollaborationAcceptanceTest,ChatSpaceDeploymentIsolationAcceptanceTest,IdeOwnerHandoffCrossNodeIntegrationTest,IdeConnectionEndedCrossNodeIntegrationTest,IdeProductionChainAcceptanceTest,IdeSharedDocumentsProductionChainAcceptanceTest,IdeLeaseExpiryAcceptanceTest \
  -Dkk-studio.it.ide.code-server-release="$work/code-server" \
  -Dkk-studio.it.ide.node="$KK_LOCALAGENT_TEST_NODE" \
  -Dkk-studio.it.ide.lease-expiry=true \
  -Dkk-studio.it.ide.studio-ui=true \
  -Dkk-studio.it.ide.playwright-module="$PWD/client/web/node_modules/@playwright/test" \
  -Dsurefire.failIfNoSpecifiedTests=false
