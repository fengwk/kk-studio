# scripts/dev/verify/supply-chain/sbom.sh — SBOM subcommand operations.
#
# Sourced by run.sh so the backend aggregate and the frontend npm project write into
# the same RUN_DIR and contribute to one summary.

cyclonedx_sbom_is_valid() {
    [[ -s "$1" ]] || return 1
    node --input-type=module - "$1" >/dev/null 2>&1 <<'NODE'
import { readFileSync } from 'node:fs'

const bom = JSON.parse(readFileSync(process.argv[2], 'utf8'))
if (bom?.bomFormat !== 'CycloneDX' ||
    typeof bom.specVersion !== 'string' || !/^\d+\.\d+$/.test(bom.specVersion) ||
    !Number.isSafeInteger(bom.version) || bom.version < 1 ||
    !Array.isArray(bom.components)) {
    process.exit(1)
}
NODE
}

run_backend_sbom() {
    local output_dir="$RUN_DIR/backend-sbom"
    echo "==> Generating backend CycloneDX aggregate SBOM"

    if env -u NVD_API_KEY JAVA_HOME="$JAVA_HOME_FOR_BUILD" mvn \
        -f "$REPO_ROOT/server/pom.xml" \
        -B -ntp -P supply-chain \
        -Ddependency-check.skip=true \
        -Dcyclonedx.skip=false \
        -DskipTests \
        "-Dsupply-chain.report.directory=$output_dir" \
        verify >"$RUN_DIR/logs/maven-sbom.log" 2>&1
    then
        if cyclonedx_sbom_is_valid "$output_dir/bom.json"; then
            BACKEND_SBOM_STATUS=PASS
        else
            BACKEND_SBOM_STATUS=FAIL
            record_failure "backend CycloneDX JSON is missing, empty, or invalid"
        fi
    else
        local rc=$?
        BACKEND_SBOM_STATUS=FAIL
        record_failure "backend CycloneDX failed (exit $rc)"
    fi
}

npm_sbom_output_dir() {
    case "$1" in
        frontend) printf '%s' "$RUN_DIR/frontend-sbom" ;;
        *) die "unknown npm project: $1" ;;
    esac
}

npm_sbom_log_file() {
    case "$1" in
        frontend) printf '%s' "$RUN_DIR/logs/npm-sbom.log" ;;
        *) die "unknown npm project: $1" ;;
    esac
}

set_npm_sbom_status() {
    case "$1" in
        frontend) FRONTEND_SBOM_STATUS=$2 ;;
        *) die "unknown npm project: $1" ;;
    esac
}

# 前端 npm 项目单独生成并记录状态与产物；失败不会被后端结论掩盖。
run_npm_sbom() {
    local project=$1
    local project_dir output_dir log_file
    project_dir=$(npm_project_dir "$project")
    output_dir=$(npm_sbom_output_dir "$project")
    log_file=$(npm_sbom_log_file "$project")
    echo "==> Generating $project CycloneDX SBOM"

    if npm --prefix "$project_dir" sbom \
        --package-lock-only \
        --sbom-format=cyclonedx \
        >"$output_dir/bom.json" 2>"$log_file"
    then
        if cyclonedx_sbom_is_valid "$output_dir/bom.json"; then
            set_npm_sbom_status "$project" PASS
        else
            set_npm_sbom_status "$project" FAIL
            record_failure "$project CycloneDX JSON is missing, empty, or invalid"
        fi
    else
        local rc=$?
        set_npm_sbom_status "$project" FAIL
        record_failure "$project CycloneDX failed (exit $rc)"
    fi
}

run_sbom() {
    run_backend_sbom
    local project
    for project in "${NPM_PROJECTS[@]}"; do
        run_npm_sbom "$project"
    done
}
