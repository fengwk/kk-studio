#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../../.."
export JAVA_HOME=${JAVA_HOME:-/usr/local/opt/jdk21}

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export MUX_INTEROP_PEER="$work/mux-interop"

(cd environment && go build -o "$MUX_INTEROP_PEER" ./internal/mux/cmd/mux-interop)
mvn -f server/pom.xml -B -ntp -pl mux -am test
npm --prefix client/web test -- src/platform/mux
