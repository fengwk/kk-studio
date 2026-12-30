#!/usr/bin/env bash
# Run the free two-node matrix using this checkout's verified Linux amd64 artifacts.
set -euo pipefail

die() { echo "distributed-e2e: $1" >&2; exit 1; }
[[ $# == 2 ]] || die 'usage: distributed-e2e.sh <verified-app> <daemon-release/linux-amd64>'
app=$(realpath -s -- "$1")
daemon=$(realpath -s -- "$2")
cd "$(dirname "$0")/../../.."
unset KK_STUDIO_REPO_ROOT
revision=$(git rev-parse --verify HEAD)
[[ ${GITHUB_SHA-$revision} == "$revision" ]] || die 'GITHUB_SHA does not match HEAD'
require_clean_head() {
  local changes
  changes=$(git status --porcelain --untracked-files=normal)
  [[ -z $changes && $(git rev-parse HEAD) == "$revision" ]] || die 'expected unchanged clean HEAD'
}
require_clean_head

version=$(node -e '
  const pom = require("node:fs").readFileSync("server/pom.xml", "utf8")
  const match = /<artifactId>kk-studio-parent<\/artifactId>\s*<version>([^<]+)<\/version>/.exec(pom)
  if (!match) process.exit(1)
  process.stdout.write(match[1])
') || die 'missing project version'
node scripts/dev/ci/app-artifact.mjs verify --dir "$app" --version "$version" \
  --source-commit "$revision" >/dev/null 2>&1 || die 'application verification failed'

stem="kk-cli-v$version-linux-amd64"
archive="$daemon/$stem.tar.gz"
for file in "$archive" "$archive.sha256" "$daemon/$stem.json"; do
  [[ -f $file && ! -L $file ]] || die 'missing or invalid daemon release file'
done
digest=$(sha256sum < "$archive" | cut -d' ' -f1)
[[ $(<"$archive.sha256") == "$digest  $stem.tar.gz" ]] || die 'daemon checksum mismatch'
node - "$daemon/$stem.json" "$revision" "$version" "$stem.tar.gz" "$digest" 2>/dev/null <<'NODE' || die 'daemon metadata mismatch'
const [file, commit, projectVersion, artifact, artifactSha256] = process.argv.slice(2)
const metadata = JSON.parse(require('node:fs').readFileSync(file, 'utf8'))
const expected = { tag: `v${projectVersion}`, commit, projectVersion, os: 'linux', arch: 'amd64',
  entrypoint: 'kk-cli', artifact, artifactSha256 }
if (!Object.entries(expected).every(([key, value]) => metadata[key] === value)) process.exit(1)
NODE

owned=()
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/distributed-e2e.XXXXXXXXXX")
cleanup() {
  local status=$? image
  for image in "${owned[@]}"; do
    command docker image rm --no-prune "$image" >/dev/null 2>&1 || {
      echo 'distributed-e2e: image cleanup failed' >&2
      status=1
    }
  done
  rm -rf -- "$work" || status=1
  exit "$status"
}
trap cleanup EXIT
mkdir -p "$work/builder/distribution"
tar -xzf "$archive" -C "$work/builder/distribution" 2>/dev/null || die 'invalid daemon archive'
for executable in kk-cli runtime/code-server/lib/node; do
  file="$work/builder/distribution/$executable"
  [[ -f $file && -x $file ]] || die 'incomplete daemon distribution'
done

project="kk-distributed-$(node -p 'crypto.randomUUID()')"
export DISTRIBUTED_PROJECT_NAME="$project" COMPOSE_DISABLE_ENV_FILE=1
export DISTRIBUTED_APP_IMAGE="$project-app:ci" DISTRIBUTED_DAEMON_IMAGE="$project-daemon:ci"
for image in "$DISTRIBUTED_APP_IMAGE" "$DISTRIBUTED_DAEMON_IMAGE"; do
  existing=$(command docker image ls -q --filter "reference=$image" 2>/dev/null) || die 'image lookup failed'
  [[ -z $existing ]] || die 'image tag already exists'
done
build_image() {
  local image=$1
  shift
  command docker buildx build --load --platform linux/amd64 --label "org.opencontainers.image.revision=$revision" \
    --tag "$image" "$@" >/dev/null 2>&1 || die "build failed: $image"
  owned+=("$image")
}
build_image "$DISTRIBUTED_APP_IMAGE" --file deploy/local/Dockerfile --target verified-artifact \
  --build-context heif-probe-src=deploy/local/media "$app"
build_image "$DISTRIBUTED_DAEMON_IMAGE" --file deploy/reliability/daemon.Dockerfile \
  --build-context "builder=$work/builder" .

require_clean_head
for image in "${owned[@]}"; do
  label=$(command docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' \
    "$image" 2>/dev/null) || die 'image inspection failed'
  [[ $label == "$revision" ]] || die 'image revision mismatch'
done
# run.sh rechecks the labels. Even a late inspection failure must not trigger its source build.
docker() {
  [[ $1 != build && $1 != buildx ]] || return 1
  command docker "$@"
}
export -f docker
export TMPDIR="$work" E2E_WORK_DIR="$work/e2e" E2E_REPORT_ROOT="$work/reports"
status=0
scripts/dev/verify/e2e/run.sh --distributed >/dev/null 2>&1 || status=$?
node --input-type=module - 2>/dev/null <<'NODE' || die 'failed or incomplete distributed matrix'
import { readFileSync } from 'node:fs'
import { ALL_CASES } from './scripts/dev/verify/e2e/run-matrix.mjs'
const { results } = JSON.parse(readFileSync(`${process.env.E2E_REPORT_ROOT}/latest/summary.json`, 'utf8'))
const known = new Set(ALL_CASES.map(c => c.id))
const required = new Set(ALL_CASES.filter(c => c.requires.has('distributed')).map(c => c.id))
const passed = new Set(), failed = []
for (const { id, status } of results) {
  if (!known.delete(id)) process.exit(1)
  if (status === 'pass') passed.add(id)
  else if (status === 'fail') failed.push(id)
  else if (status !== 'skip') process.exit(1)
}
const missing = [...required].filter(id => !passed.has(id))
console.log(`total=${results.length} pass=${passed.size} fail=${failed.length} skip=${results.length - passed.size - failed.length} distributed=${required.size - missing.length}/${required.size}`)
if (failed.length) console.log(`failed: ${failed.join(', ')}`)
if (missing.length) console.log(`distributed not passed: ${missing.join(', ')}`)
if (failed.length || missing.length || required.size < 10) process.exitCode = 1
NODE
[[ $status == 0 ]] || die 'distributed runner failed'
