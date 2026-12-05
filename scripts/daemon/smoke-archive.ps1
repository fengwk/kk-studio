[CmdletBinding()]
param([Parameter(Mandatory = $true)][string] $Archive)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Archive -PathType Leaf)) { throw "archive not found: $Archive" }
$name = [IO.Path]::GetFileName($Archive)
if ($name -notmatch '^kk-cli-v([0-9A-Za-z._+-]+)-windows-amd64\.tar\.gz$') { throw "unexpected archive name: $name" }
$expectedVersion = $Matches[1]
$tarPath = Join-Path $env:SystemRoot 'System32\tar.exe'
if (-not (Test-Path -LiteralPath $tarPath -PathType Leaf)) {
    $tarPath = (Get-Command tar.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
}
$temp = Join-Path ([IO.Path]::GetTempPath()) ("kk-cli-smoke-" + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $temp | Out-Null
try {
    & $tarPath -xzf $Archive -C $temp
    if ($LASTEXITCODE -ne 0) { throw 'cannot extract daemon archive' }
    $binary = Join-Path $temp 'kk-cli.exe'
    foreach ($required in @($binary, (Join-Path $temp 'runtime\code-server\out\node\entry.js'), (Join-Path $temp 'ide-extension\extension.cjs'), (Join-Path $temp 'ide-extension\bridge.cjs'), (Join-Path $temp 'ide-extension\documents.cjs'), (Join-Path $temp 'ide-extension\framing.cjs'), (Join-Path $temp 'ide-extension\host-actions.cjs'), (Join-Path $temp 'ide-extension\package.json'), (Join-Path $temp 'runtime-manifest.json'), (Join-Path $temp 'LICENSE'), (Join-Path $temp 'THIRD_PARTY_NOTICES'))) {
        if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "archive entry missing: $required" }
    }
    $extensionTests = Get-ChildItem -LiteralPath (Join-Path $temp 'ide-extension') -Recurse -File -Filter '*.test.cjs' |
        Select-Object -First 1
    if ($null -ne $extensionTests) { throw 'release archive unexpectedly contains the IDE extension test suite' }
    $codeServer = Join-Path $temp 'runtime\code-server'
    $node = Join-Path $codeServer 'lib\node.exe'
    if (-not (Test-Path -LiteralPath $node -PathType Leaf)) { throw 'archive is missing bundled Node' }
    $probe = Join-Path $codeServer 'lib\vscode\.kk-studio-smoke-runtime.mjs'
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'smoke-runtime.mjs') -Destination $probe
    $savedEnv = @{}
    try {
        foreach ($variable in @('NODE_OPTIONS', 'NODE_PATH', 'npm_config_arch')) {
            $savedEnv[$variable] = [Environment]::GetEnvironmentVariable($variable)
            [Environment]::SetEnvironmentVariable($variable, $null)
        }
        & $node $probe
        if ($LASTEXITCODE -ne 0) { throw 'bundled code-server runtime smoke failed' }
        & $node (Join-Path $PSScriptRoot 'smoke-localagent.mjs') $temp $expectedVersion
        if ($LASTEXITCODE -ne 0) { throw 'bundled LocalAgent runtime smoke failed' }
    }
    finally {
        foreach ($variable in $savedEnv.Keys) {
            [Environment]::SetEnvironmentVariable($variable, $savedEnv[$variable])
        }
    }
    $version = & $binary --version
    if ($LASTEXITCODE -ne 0 -or $version -cne "kk-cli $expectedVersion") { throw 'kk-cli --version failed' }
    Write-Output "archive smoke ok: $name ($version)"
}
finally {
    Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue
}
