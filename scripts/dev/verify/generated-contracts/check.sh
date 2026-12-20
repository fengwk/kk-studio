#!/usr/bin/env bash
# 校验前端 HTTP 契约、浏览器/Daemon 控制协议代码与能力 schema 是否漂移。
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"

# 生成器用真实 Boot4/Jackson3 mapper，必须与 CI 相同的 JDK 21。
JDK21=${JAVA_HOME_21:-${JAVA_HOME:-}}
if [ -z "$JDK21" ]; then
  echo "ERROR: set JAVA_HOME_21 (or JAVA_HOME) to a JDK 21 before running the targeted web reactor" >&2
  exit 1
fi

cd "$REPO_ROOT"
node "$SCRIPT_DIR/capabilities.mjs" --check
node "$SCRIPT_DIR/local-runtimes.mjs" --check
CAPABILITY_VERSION_BASE_REF=${CAPABILITY_VERSION_BASE_REF:-HEAD} node "$SCRIPT_DIR/capability-versions.mjs" --check
"$REPO_ROOT/environment/scripts/check-generated.sh"
"$SCRIPT_DIR/control-proto.sh" --check
"$SCRIPT_DIR/register-goldens.sh" --check
exec env JAVA_HOME="$JDK21" mvn -f "$REPO_ROOT/server/pom.xml" -q -pl web -am \
  -Dtest=TsContractArtifactTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
