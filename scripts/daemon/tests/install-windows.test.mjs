/**
 * Static and optional native contracts for the Windows daemon installer.
 *
 * The repository's default script tests run on Linux, where the Windows-only ScheduledTasks module
 * does not exist. These tests therefore inspect lifecycle and security ordering directly from the
 * shipped `install.ps1` so per-card isolation, the operation-lock helper, update-without-config
 * and stop/publication ordering stay verifiable everywhere.
 *
 * The release workflow executes the actual Windows release archive on a Windows host; these source
 * contracts keep installer ownership, permissions and direct Go-daemon argv behavior verifiable on
 * every development host.
 */

import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import path from 'node:path'
import { describe, it, test } from 'node:test'

import { REPOSITORY_ROOT } from './support/release-fixture.mjs'
import { assertIncludesAll, assertIncludesNone, assertInOrder } from './support/source-order.mjs'

const INSTALL_SCRIPT = path.join(REPOSITORY_ROOT, 'scripts/daemon/install.ps1')

const scriptBytes = () => readFileSync(INSTALL_SCRIPT)
/** The script text without its UTF-8 BOM. */
const scriptText = () => readFileSync(INSTALL_SCRIPT, 'utf8').replace(/^﻿/, '')

/** Extract one top-level PowerShell function for stable ordering assertions. */
function functionBody(name) {
  const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const match = new RegExp(`^function ${escaped} \\{\\n([\\s\\S]*?)(?=^function |$(?![\\s\\S]))`, 'm').exec(scriptText())
  assert.ok(match, `PowerShell function not found: ${name}`)
  return match[1]
}

test('Windows ACL sandbox keeps the synthetic tar result separate from the string Archive parameter', () => {
  const probe = readFileSync(new URL('./install-windows-acl.ps1', import.meta.url), 'utf8')
  const result = probe.match(/\$(\w+)\s*=\s*Invoke-NativeProcess -Executable \$tar\b/i)
  assert.ok(result, 'missing synthetic archive creation')
  // PowerShell variable names are case-insensitive, even for an omitted parameter.
  assert.notEqual(result[1].toLowerCase(), 'archive')
})

describe('Windows installer surface: public entry, UUID helper and PowerShell 5.1 compatibility', () => {
  it('declares the strict Windows PowerShell 5.1 contract', () => {
    const text = scriptText()
    assert.ok(existsSync(INSTALL_SCRIPT))
    // PS 5.1 must decode the Chinese messages as UTF-8, not the host ANSI code page.
    assert.deepEqual([...scriptBytes().subarray(0, 3)], [0xef, 0xbb, 0xbf])
    assert.ok(text.startsWith('#Requires -Version 5.1\n'))
    assert.ok(text.includes('Set-StrictMode -Version Latest'))
    assert.ok(text.includes('$ErrorActionPreference = "Stop"'))
    assert.doesNotMatch(text, /^\+/m)
  })

  it('lists every accepted command and the bounded layout in the help', () => {
    const usage = functionBody('Write-Usage')
    const accepted = [...scriptText().match(/\[ValidateSet\(([^)]*)\)\]/)[1].matchAll(/"([^"]+)"/g)].map(match => match[1])
    const listed = [...usage.matchAll(/\.\\install\.ps1 (\w+)/g)].map(match => match[1])
    assert.deepEqual(listed.toSorted(), accepted.toSorted())
    assert.doesNotMatch(scriptText(), /-EnvironmentId\b/)
    assertIncludesAll(usage, [
      '-Env <deploymentUUID>.<environmentId>',
      '-Version',
      'Fixed layout under %USERPROFILE%\\.kk-studio\\environments:\n  install.lock (shared local operation lock)\n  <selector>\\: daemon.json, daemon.token, daemon.lock, lib, ide, .work,\n  last-operation.json',
      'last-operation.json',
      'install.lock',
      'kk-cli and the code-server runtime',
      'no mutable "latest" release',
      'bounded, private program/configuration snapshot',
      '60 seconds of live READY',
      'separate per-user logon task',
      'refuses a busy operation lock',
      'If binding fails during reinstall, the installer tries to restart\nonly the service it stopped',
      'Updates keep one bounded, private program/configuration snapshot',
      '[-DeleteCardData]',
      'Pass -DeleteCardData to explicitly remove',
      'Task Scheduler does not capture daemon stdout/stderr',
      'best effort settings',
    ])
  })

  it('requires the canonical selector and an explicit version', () => {
    assertIncludesAll(scriptText(), [
      '[ValidateSet("install", "update", "status", "uninstall", "help", "recover")]',
      '[string] $Env',
      '$script:UuidPattern = "^[0-9a-f]{8}-',
      '$script:InstallParameterNames = @("Env", "Version", "Studio")',
      '$script:UpdateParameterNames = @("Env", "Version")',
    ])
    assertIncludesAll(functionBody('Assert-EnvSelector'), [
      '$parts[0] -cnotmatch $script:UuidPattern',
      '[long]::TryParse($parts[1], [ref] $number)',
      'canonical lowercase UUID',
      '$script:TargetSelector = $Value',
    ])
    assertIncludesAll(functionBody('Get-ReleaseArchive'), [
      'Assert-Version -Value $Version',
      '$tag = "v$($script:TargetVersion)"',
      '$asset = "kk-cli-$tag-windows-amd64.tar.gz"',
    ])
    // No mutable latest release may be resolved.
    assert.ok(!scriptText().includes('releases/latest'))
  })

  it('preflights installation binding inputs and delivers the credential only over stdin', () => {
    const text = scriptText()
    assertInOrder(text, '$script:BindCode = $null', '$script:BindCode = [string] $env:KK_STUDIO_BIND_CODE', 'Remove-Item Env:KK_STUDIO_BIND_CODE')
    const validation = functionBody('Assert-InstallBindingInputs')
    assertIncludesAll(validation, [
      '缺少安装凭据。请在 Studio 中复制完整的安装命令后重新运行。',
      '[Text.Encoding]::UTF8.GetByteCount($script:BindCode) -gt 4096',
      String.raw`$Studio -cnotmatch '\Ahttps?://[^/?#@\s\p{Cc}]+/?\z'`,
      '-Studio 必须是 Studio 的地址，例如 https://studio.example.com。',
      '$script:StudioOrigin = $Studio',
    ])
    assertIncludesNone(validation, ['[Uri]', '[Net.IPAddress]'])
    assertInOrder(functionBody('Invoke-Install'), 'Assert-OptionSet', 'Assert-InstallBindingInputs', 'Invoke-InstallCommon')
    const bind = functionBody('Invoke-DaemonBind')
    assertIncludesAll(bind, [
      '"daemon", "bind", "--studio", $script:StudioOrigin',
      '"--env", $script:TargetSelector',
      'RedirectStandardInput = $true',
      'EnvironmentVariables.Remove("KK_STUDIO_BIND_CODE")',
      'StandardInput.BaseStream',
      '$inputStream.Write($line, 0, $line.Length)',
      'catch [IO.IOException]',
      '$inputStream.Close()',
      '$process.StandardOutput.ReadToEndAsync()',
      '$process.StandardError.ReadToEndAsync()',
      '$process.ExitCode',
      '.Replace($bindCode, "[已脱敏]")',
      'BIND_CODE_INVALID',
      '无法与 Studio 完成连接。请确认这台电脑可以访问 $($script:StudioOrigin) 后重新运行安装命令。详细信息：$errorLine',
    ])
    const argumentsBuilder = bind.slice(bind.indexOf('$startInfo.Arguments ='), bind.indexOf('$startInfo.UseShellExecute'))
    assertIncludesNone(argumentsBuilder, ['$bindCode', '$script:BindCode', '"--code"'])
    assertIncludesNone(bind, ['Write-Host', 'Write-Output', '$inputFailed', '（退出码'])
    assertIncludesNone(functionBody('Write-LastOperation'), ['BindCode', 'StudioOrigin', 'daemon bind'])
    assertIncludesAll(functionBody('Assert-OptionSet'), ['$Allowed -notcontains $name'])
    assert.ok(text.includes('$script:UpdateParameterNames = @("Env", "Version")'))
  })

  it('needs no user JRE or Node to execute the daemon', () => {
    const text = scriptText()
    assert.ok(!text.includes('Get-Command "node.exe"'))
    assert.ok(text.includes('kk-cli.exe'))
  })

  it('can be dot-sourced without running the installer entrypoint', () => {
    assert.ok(scriptText().includes('if ($MyInvocation.InvocationName -ne ".")'))
  })
})

describe('Windows installer security: card isolation, credentials and task ownership fail closed', () => {
  it('scopes the task and every managed path by the environment selector', () => {
    assertIncludesAll(scriptText(), [
      '"kk-cli-$($script:CurrentSid)-$($script:TargetSelector)"',
      'Managed by $($script:ManagedBy); ownerSid=$($script:CurrentSid); selector=$($script:TargetSelector)',
      '$script:EnvironmentsRoot = Join-Path $script:InstallRoot "environments"',
      '$script:EnvironmentRoot = Join-Path $script:EnvironmentsRoot $script:TargetSelector',
      '$script:WorkDirectory = Join-Path $script:EnvironmentRoot ".work"',
      '$script:LastOperation = Join-Path $script:EnvironmentRoot "last-operation.json"',
    ])
    const body = functionBody('Assert-ManagedLayout')
    assertIncludesAll(body, [
      'Test-Path -LiteralPath $script:InstalledLib',
      '未自动回滚，未知文件未变更',
      'Assert-PrivateDirectory',
      '$script:LastOperation',
    ])
    assertIncludesNone(body, ['Remove-Item', 'Move-Item', 'Set-Acl'])
  })

  it('validates managed files by metadata only and requires a private ACL', () => {
    const body = functionBody('Assert-PrivateFile')
    assertIncludesAll(body, [
      'Get-Item -LiteralPath',
      'ReparsePoint',
      '$item.Length',
      'Get-Acl -LiteralPath',
      'AreAccessRulesProtected',
      'GetAccessRules',
      'AccessControlType]::Allow',
      'ReadData',
      '$ExpectedOwnerSid',
      'must not contain a deny-read ACE',
    ])
    assertIncludesNone(body, ['Get-Content', 'ReadAllText', 'ReadAllBytes', 'OpenRead', 'StreamReader'])
  })

  it('turns an absent task into null without hiding scheduler failures', () => {
    const body = functionBody('Find-DaemonTask')
    assertIncludesAll(body, ['Get-ScheduledTask -ErrorAction Stop', '$_.TaskPath -eq', '$_.TaskName -eq $script:TaskName'])
    assert.ok(!body.includes('Get-ScheduledTask -TaskName'))
  })

  it('does not create or remove PATH entries or a per-card PATH marker', () => {
    assertIncludesNone(scriptText(), [
      'PathEntryMarker',
      '.kk-cli-path-entry',
      'Add-InstalledProgramToUserPath',
      'Remove-InstalledProgramFromUserPath',
      'GetEnvironmentVariable("Path", "User")',
      'SetEnvironmentVariable("Path",',
    ])
  })

  it('rejects removed config inputs and unknown or misplaced options', () => {
    assertIncludesAll(functionBody('Assert-OptionSet'), [
      '$script:InstallParameterNames + "DeleteCardData"',
      '$script:InvocationParameters.ContainsKey($name)',
      '$Allowed -notcontains $name',
      'does not accept -$name',
    ])
    const install = functionBody('Invoke-Install')
    assertIncludesAll(install, ['Assert-OptionSet -ForCommand "install" -Allowed $script:InstallParameterNames'])
    const update = functionBody('Invoke-Update')
    assertIncludesAll(update, ['Assert-OptionSet -ForCommand "update" -Allowed $script:UpdateParameterNames'])
    assertIncludesAll(functionBody('Invoke-Status'), ['Assert-OptionSet -ForCommand ', '-Allowed @("Env")'])
    assertIncludesAll(functionBody('Invoke-Uninstall'), [
      'Assert-OptionSet -ForCommand "uninstall" -Allowed @("Env", "DeleteCardData")',
    ])
  })

  it('deletes card data only under the held lock', () => {
    const remove = functionBody('Remove-CardData')
    assertIncludesAll(remove, [
      'Get-ChildItem -LiteralPath $script:EnvironmentRoot -Force',
      'Remove-CardDataItem -Item $item',
      'Remove-Item -LiteralPath $script:EnvironmentRoot -Force -ErrorAction Stop',
      '$script:CardDeleted = $true',
    ])
    const item = functionBody('Remove-CardDataItem')
    assertInOrder(item, 'ReparsePoint', '[IO.Directory]::Delete($Item.FullName, $false)', 'return', 'Get-ChildItem')
    assertIncludesNone(item, ['-Recurse'])
    assertInOrder(functionBody('Complete-LockedSuccess'), 'Remove-CardData', '$script:CardDeleted -and $Code -eq 0', 'Write-LastOperation -Result "succeeded"')
  })

  it('owns the task through an exact per-user, per-card marker', () => {
    const body = functionBody('Assert-ManagedTask')
    assertIncludesAll(body, [
      "$Task.PSObject.Properties['Actions']",
      '$actions.Count -ne 1',
      '$action.Execute',
      '$action.Arguments',
      '$action.WorkingDirectory',
      'ConvertTo-WindowsCommandLine -Arguments (New-DaemonArgumentList)',
      '$arguments.Equals($expectedArguments, [StringComparison]::Ordinal)',
      'Equals',
      '[StringComparison]::OrdinalIgnoreCase',
      "$Task.PSObject.Properties['Principal']",
      'UserId',
      'Convert-AccountNameToSid',
      '$principalSid -ne $script:CurrentSid',
      '$Task.TaskName -ne $script:TaskName',
      '$Task.Description -ne $script:TaskDescription',
      '$script:InstalledDaemon',
      '拒绝操作非受管计划任务',
      '不要伪造所有权标记',
    ])
    // Paths compare literally instead of as wildcard globs, and the task actions are read as a list.
    assert.doesNotMatch(body, /-notlike|\$Task\.Action(?!s)/u)
    // Ownership assertions never touch (or repair) the conflicting task.
    assertIncludesNone(body, ['Stop-ScheduledTask', 'Unregister-ScheduledTask', 'Remove-Item', 'Register-ScheduledTask'])
  })

  it('executes the daemon directly in the scheduled action, without wrapper or redirection', () => {
    const body = functionBody('New-DaemonScheduledTaskDefinition')
    assertIncludesAll(body, [
      'New-ScheduledTaskAction -Execute $DaemonExecutable',
      '-Argument $serializedArguments',
      '-WorkingDirectory $WorkingDirectory',
      'New-ScheduledTaskTrigger -AtLogOn -User $UserSid',
      '-LogonType Interactive -RunLevel Limited',
      '-ExecutionTimeLimit ([TimeSpan]::Zero)',
      '-MultipleInstances IgnoreNew',
      '-RestartCount 3',
      '-RestartInterval (New-TimeSpan -Minutes 1)',
    ])
    assertIncludesNone(body, ['cmd.exe', 'powershell.exe', 'pwsh.exe', 'Start-Process', 'RedirectStandard', '2>&1', 'Highest'])
  })

  it('always quotes task arguments through the dedicated serializer', () => {
    const definition = functionBody('New-DaemonScheduledTaskDefinition')
    assert.ok(definition.includes('ConvertTo-WindowsCommandLine -Arguments $DaemonArguments'))
    assert.ok(!definition.includes('$DaemonArguments -join'))
    const serializer = functionBody('ConvertTo-WindowsCommandLineArgument')
    assert.ok(serializer.includes('2 * $backslashes'))
    assert.ok(serializer.includes("$builder.Append('\"')"))
    assertIncludesNone(serializer, ['notmatch', 'return $Argument'])
  })

  it('starts the bound card directly and supplies the staged distribution directory', () => {
    assertIncludesAll(functionBody('New-DaemonArgumentList'), [
      'return @("daemon", "start", $script:TargetSelector, "--runtime-dir", $script:InstalledLib)',
    ])
    assertIncludesNone(functionBody('New-DaemonArgumentList'), ['ToBase64String', 'daemon.json', 'daemon.token'])
    assertIncludesAll(functionBody('Invoke-InstallPreflight'), ['-WorkingDirectory $script:InstalledLib', '-DaemonExecutable $script:InstalledDaemon'])
  })

  it('captures natively without encoding and can set a working directory', () => {
    const capture = functionBody('Invoke-NativeProcess')
    assertIncludesAll(capture, ['[AllowEmptyString()][string] $WorkingDirectory', '$startInfo.WorkingDirectory = $WorkingDirectory'])
    assertIncludesNone(capture, ['ToBase64String', '--base64-args', 'ArgumentList'])
    assertInOrder(
      capture,
      '$process.StandardOutput.ReadToEndAsync()',
      '$process.StandardError.ReadToEndAsync()',
      '$process.WaitForExit()',
      '$stdout.GetAwaiter().GetResult()',
      '$stderr.GetAwaiter().GetResult()',
      '$process.ExitCode',
      '$process.Dispose()',
    )
  })

  it('unpacks the release archive privately and verifies its daemon and runtime layout', () => {
    const body = functionBody('Assert-DownloadedArchive')
    assertIncludesAll(body, [
      'Get-Command "tar.exe"',
      'New-PrivateDirectory -Path $script:StagedLib',
      '$archiveName = Split-Path -Leaf $script:DownloadedArchive',
      '-Arguments @("-xzf", $archiveName, "-C", "lib")',
      'exit code $($unpack.ExitCode)',
      'kk-cli.exe',
      'runtime\\code-server\\lib\\node.exe',
      'runtime\\code-server\\out\\node\\entry.js',
      'ide-extension\\extension.cjs',
      'runtime-manifest.json',
      '@("--version")',
      'daemon --version does not match resolved release tag',
    ])
    assert.ok(scriptText().includes('$script:StagedLib = Join-Path $script:DownloadDirectory "lib"'))
  })

  it('stages with ASCII relative tar arguments', () => {
    const body = functionBody('Stage-WorkProgram')
    assertIncludesAll(body, [
      '-Arguments @("-xzf", "archive.tar.gz", "-C", "lib")',
      '-WorkingDirectory $script:WorkDirectory',
      'exit code $($unpack.ExitCode)',
    ])
    assertIncludesNone(body, ['-Arguments @("-xzf", $archive', '-Arguments @("-xzf", $script:'])
    assertInOrder(body, 'exit code $($unpack.ExitCode)', 'Assert-BoundedManagedProgram -Path $lib', 'return $lib')
  })
})

describe('Windows installer lifecycle: validation and lock ownership precede every destructive transition', () => {
  it('binds fresh and existing cards at their required points and publishes only after the run lock releases', () => {
    assertInOrder(
      functionBody('Invoke-InstallCommon'),
      'Initialize-HostContext',
      'Invoke-InstallPreflight -Operation $Operation',
      '$script:PhaseCode = "lock"',
      'New-PrivateDirectory -Path $directory',
      'Start-InstallLockHelper -HelperRoot $plan.HelperRoot',
      'Invoke-LockedInstallUpdate -Operation $Operation -Plan $plan',
    )
    assert.match(
      functionBody('Invoke-InstallCommon'),
      /foreach \(\$directory in @\(\$script:InstallRoot, \$script:EnvironmentsRoot, \$script:EnvironmentRoot\)\) \{/,
    )
    const preflight = functionBody('Invoke-InstallPreflight')
    assertInOrder(
      preflight,
      'Assert-Version -Value $Version',
      'Assert-ManagedLayout',
      'Get-ReleaseArchive',
      'Assert-DownloadedArchive',
      'if ($Operation -eq "update")',
      'Invoke-DaemonCheck -StagedLib $script:StagedLib',
      'elseif (-not $existingCard)',
      'Invoke-DaemonBind -StagedLib $script:StagedLib',
      'New-ManagementCopy',
      'New-DaemonScheduledTaskDefinition',
    )
    assert.equal((preflight.match(/Invoke-DaemonCheck/g) ?? []).length, 1)

    const locked = functionBody('Invoke-LockedInstallUpdate')
    assertInOrder(
      locked,
      'Assert-ManagedLayout',
      '$script:PhaseCode = "stage"',
      'Stage-WorkProgram',
      '$script:PhaseCode = "stop"',
      'Stop-DaemonTaskAndWait',
      'if ($Operation -eq "install" -and $Plan.ExistingCard)',
      'Invoke-DaemonBind -StagedLib $stagedLib',
      'Invoke-DaemonCheck -StagedLib $stagedLib',
      'if ($Operation -eq "install")',
      'Join-Path $script:WorkDirectory "awaiting-ready"',
      'Publish-Program -StagedLib $stagedLib -Update:($Operation -eq "update")',
      'Register-ManagedDaemonTask -Definition $Plan.Definition',
      'Start-AndVerifyManagedUpgrade',
      'Start-AndVerifyDaemonTask -WaitForReady',
    )
    assert.equal((locked.match(/Invoke-DaemonCheck/g) ?? []).length, 1)
    assertInOrder(functionBody('Register-ManagedDaemonTask'), 'Find-DaemonTask', 'Assert-ManagedTask -Task $existing', 'Register-ScheduledTask')
    assertInOrder(
      functionBody('Start-AndVerifyDaemonTask'),
      'Join-Path $script:WorkDirectory "ready"',
      'Start-ScheduledTask',
      'if ($running -and (-not $WaitForReady -or (Test-Path -LiteralPath $receipt -PathType Leaf)))',
      'return',
      'if ($WaitForReady -and $running)',
      '尚未确认连接到 Studio',
    )
  })

  it('publishes a fresh install without requiring an update transaction', () => {
    const publish = functionBody('Publish-Program')
    assertIncludesAll(publish, [
      '[Parameter(Mandatory = $true)][string] $StagedLib',
      '[switch] $Update',
      'if ($Update) {',
      'else {',
      '$candidate = $StagedLib',
    ])
    assertInOrder(publish, 'if ($Update) { Write-UpgradeJournal -State "old-moved" }', 'Move-Item -LiteralPath $candidate -Destination $script:InstalledLib', 'if ($Update) { Write-UpgradeJournal -State "published" }')
    const installBranch = publish.slice(publish.indexOf('    }\n    else {'), publish.indexOf('    $candidate = $StagedLib'))
    assertIncludesNone(installBranch, ['Upgrade', 'Write-UpgradeJournal', 'Throw-Failure'])
  })

  it('keeps a retired previous program recoverable when non-update publication fails before candidate move', () => {
    const publish = functionBody('Publish-Program')
    assert.match(publish, /try \{\s*if \(\$Update\) \{ Write-UpgradeJournal -State "old-moved" \}/)
    assert.match(publish, /Move-Item -LiteralPath \$candidate -Destination \$script:InstalledLib -ErrorAction Stop/)
    assert.match(publish, /catch \{[\s\S]*-not \$Update -and \$movedPrevious -and -not \(Test-Path -LiteralPath \$script:InstalledLib\)[\s\S]*Move-Item -LiteralPath \$retired -Destination \$script:InstalledLib[\s\S]*throw\s*\}/)
    const cleanup = functionBody('Remove-WorkDirectory')
    assertInOrder(cleanup, 'Test-Path -LiteralPath $script:InstalledLib', '"retired-lib"', 'return', 'Remove-Item -LiteralPath $script:WorkDirectory')
  })

  it('resumes a stopped existing-card task only when binding fails before publication', () => {
    const install = functionBody('Invoke-LockedInstallUpdate')
    const existingCardBind = install.slice(
      install.indexOf('if ($Operation -eq "install" -and $Plan.ExistingCard) {'),
      install.indexOf('$script:PhaseCode = "validate"'),
    )
    assert.match(existingCardBind,
      /try\s*\{\s*Invoke-DaemonBind -StagedLib \$stagedLib\s*\}\s*catch\s*\{\s*Resume-StoppedDaemonTask\s+throw\s*\}/)

    const resume = functionBody('Resume-StoppedDaemonTask')
    assertIncludesAll(resume, [
      'Start-ScheduledTask -TaskName $script:TaskName -TaskPath "\\" -ErrorAction Stop',
      '$script:TaskResumed = $true',
      '$script:TaskResumeFailure = $_.Exception.Message',
    ])
    assert.match(resume, /^\s*if \(-not \$script:StopAttempted\)\s*\{\s*return\s*\}\s*try\s*\{\s*Start-ScheduledTask\b/)
    assertInOrder(resume, 'try {', 'Start-ScheduledTask', 'catch {', '$script:TaskResumeFailure = $_.Exception.Message')

    const diagnostics = functionBody('Write-LockedFailureDiagnostics')
    assertInOrder(diagnostics, 'if ($script:Published -and $null -ne $script:Upgrade.Directory) {', 'elseif ($script:TaskResumed) {', 'elseif ($script:StopAttempted -and -not $script:Upgrade.RollbackApplied) {')
    assertIncludesAll(diagnostics, [
      '已请求重新启动原服务，请在 Studio 确认连接状态。',
      '原服务未能重新启动：$($script:TaskResumeFailure)',
    ])
  })

  it('holds install.lock from a separate helper copy and waits for daemon.lock', () => {
    const start = functionBody('Start-InstallLockHelper')
    assertIncludesAll(start, [
      'ConvertTo-WindowsCommandLine -Arguments @(',
      '"install-lock", "hold", $script:EnvironmentsRoot',
      'RedirectStandardInput = $true',
      '$process.StandardOutput.ReadLineAsync()',
      '$code -eq 75',
      '另一个安装操作正在执行',
    ])
    assertIncludesAll(functionBody('Remove-WorkDirectory'), ['Remove-Item -LiteralPath $script:WorkDirectory -Recurse -Force -ErrorAction Stop', '$script:CleanupFailed = $true'])
    assertIncludesAll(functionBody('Stop-InstallLockHelper'), [
      '$process.StandardInput.Close()',
      '$process.WaitForExit',
      '锁由进程退出释放',
      '$script:LockReleaseFailed = $true',
    ])
    // A lock helper that fails to exit cleanly is not a leftover temporary file.
    assert.doesNotMatch(functionBody('Stop-InstallLockHelper'), /CleanupFailed/u)
    assertIncludesAll(functionBody('Invoke-Main'), [
      'if (($script:CleanupFailed -or $script:LockReleaseFailed) -and $null -eq $failure -and $code -eq 0) { $code = 1 }',
    ])
    assertIncludesAll(functionBody('Invoke-LockWait'), [
      '"install-lock", "wait", $script:EnvironmentRoot',
      '76 {',
    ])
    const copy = functionBody('New-ManagementCopy')
    assertIncludesAll(copy, [
      'kk-cli.exe',
      '独立管理副本不完整',
    ])
    // The helper copy is cleaned only by a bounded temporary-directory remover after it exits.
    assertIncludesAll(functionBody('Remove-ManagedTemporaryDirectory'), ['GetTempPath', 'StartsWith($root + "\\"', '拒绝删除非临时目录'])
    assertInOrder(
      functionBody('Invoke-Main'),
      'Stop-InstallLockHelper',
      'Remove-ManagedTemporaryDirectory -Path $script:ManagementDirectory',
      'Remove-ManagedTemporaryDirectory -Path $script:DownloadDirectory',
    )
  })

  it('journals an update before stopping and swaps with a private bounded previous-program snapshot', () => {
    const install = functionBody('Invoke-LockedInstallUpdate')
    assertInOrder(install, 'Prepare-UpgradeTransaction -StagedLib $stagedLib', 'Stop-DaemonTaskAndWait', 'Refresh-ManagedCodeStateSnapshot', 'Publish-Program')
    assertInOrder(functionBody('Prepare-UpgradeTransaction'),
      'Register-UpgradeRecoveryTask', 'previous-lib', 'previous-state',
      'Write-UpgradeJournal -State "prepared"', 'Set-DaemonTaskEnabled -Enabled:$false')
    assertIncludesAll(functionBody('Prepare-UpgradeTransaction'), [
      'Copy-Item -LiteralPath $script:InstalledLib',
      'candidate-lib',
      'managed-recovery-helper',
      'Copy-PrivateFile -Source (Join-Path $StagedLib "kk-cli.exe")',
      'New-ManagedCodeStateSnapshot -SnapshotDirectory $stateDirectory',
    ])
    assertIncludesAll(functionBody('Get-ManagedCodeStatePaths'), [
      'daemon.json', 'configuration-$hex.json', 'runtime-invocations.json',
    ])
    assertIncludesNone(functionBody('Get-ManagedCodeStatePaths'), ['last-operation.json', 'daemon.token'])
    assertIncludesAll(functionBody('New-ManagedCodeStateSnapshot'), ['Copy-PrivateFile -Source $statePath', 'snapshot.json'])
    assertIncludesAll(functionBody('Refresh-ManagedCodeStateSnapshot'), [
      'final-state', 'Move-Item -LiteralPath $staging -Destination $final',
      'Write-UpgradeJournal -State "prepared"',
    ])
    assertIncludesNone(functionBody('New-ManagedCodeStateSnapshot'), ['last-operation.json', 'daemon.token', 'local-turns', 'user-data'])
    assertIncludesAll(functionBody('Publish-Program'), [
      'Write-UpgradeJournal -State "old-moved"',
      'Move-Item -LiteralPath $candidate -Destination $script:InstalledLib',
      'Write-UpgradeJournal -State "published"',
    ])
    assertIncludesAll(functionBody('Restore-UpgradeTransaction'), [
      'Stop-DaemonTaskIfRunning',
      'previous-lib',
      'Restore-ManagedCodeState',
      '$script:Upgrade.RollbackApplied = $true',
      '$script:Upgrade.RollbackOnline = $proof',
      'managed-live',
    ])
    assertIncludesAll(functionBody('Write-LastOperation'), ['rollbackOnline = $script:Upgrade.RollbackOnline'])
    assertIncludesAll(functionBody('Remove-WorkDirectory'), ['managed-live', 'managed-recovery.ps1'])
    assertIncludesAll(functionBody('Stage-WorkProgram'), ['if ($item.Name -eq "managed-live") { continue }'])
    assertIncludesAll(functionBody('Invoke-UpgradeRecovery'), [
      'managed-recovery-helper', 'Start-InstallLockHelper', 'transaction.json', 'journalState -eq "committed"',
      'Write-LastOperation -Result "failed" -ErrorCode "rolled_back"', 'Complete-UpgradeRollback',
    ])
    assertIncludesAll(functionBody('Read-UpgradeRecoveryJournal'), [
      'transaction.json', 'Throw-Failure "更新恢复记录无效；原子任务与事务文件均予以保留。"',
    ])
    assert.match(functionBody('Get-RecoveryPowerShell'),
      /Join-Path \$env:SystemRoot "System32\\WindowsPowerShell\\v1\.0\\powershell\.exe"/)
    assertIncludesAll(functionBody('Register-UpgradeRecoveryTask'), [
      '$powerShell = Get-RecoveryPowerShell', 'New-ScheduledTaskAction -Execute $powerShell',
      'New-ScheduledTaskTrigger -AtLogOn', '-RestartCount 10', '-RestartInterval (New-TimeSpan -Minutes 1)',
      'New-ScheduledTaskTrigger -Once', '-RepetitionDuration (New-TimeSpan -Days 1)', '-Trigger @($logon, $watch)',
      'managed-recovery.ps1', 'Register-ScheduledTask -TaskName $script:RecoveryTaskName',
    ])
    assertIncludesAll(functionBody('Assert-ManagedRecoveryTask'), [
      '$Task.Description -cne $script:RecoveryTaskDescription', '$expectedArguments', '$script:CurrentSid',
      '$expectedExecutable = Get-RecoveryPowerShell', '.Equals($expectedExecutable, [StringComparison]::OrdinalIgnoreCase)',
    ])
    assertIncludesAll(functionBody('Restore-ManagedCodeState'), [
      '$script:Upgrade.StateDirectory', 'daemon.json', 'Get-ManagedCodeStatePaths', 'Publish-PrivateFile',
    ])
    assertIncludesAll(functionBody('Complete-UpgradeTransactionDirectory'), [
      'managed-upgrade-completed', 'Move-Item -LiteralPath $script:Upgrade.Directory', '$script:Upgrade.Directory = $null',
    ])
    assertIncludesAll(functionBody('Get-ManagedCodeStatePaths'), ['runtime-invocations.json'])
    assertIncludesNone(functionBody('Restore-ManagedCodeState'), ['last-operation.json', 'daemon.token', 'local-turns'])
    assertIncludesAll(functionBody('Complete-UpgradeCommit'), [
      'Write-UpgradeJournal -State "committed"', 'Set-DaemonTaskEnabled -Enabled:$true',
      'Remove-UpgradeRecoveryTask',
    ])
  })

  it('rejects same-version updates before writing any recovery record', () => {
    const prepare = functionBody('Prepare-UpgradeTransaction')
    assertIncludesAll(prepare, [
      '$script:Upgrade.OldVersion = Get-InstalledVersion',
      '$script:Upgrade.OldVersion -ceq $script:TargetVersion',
      'Throw-Failure "目标版本与当前版本相同；升级未开始。"',
    ])
    assertInOrder(
      prepare,
      'Assert-BoundedManagedProgram -Path $script:InstalledLib',
      '$script:Upgrade.OldVersion = Get-InstalledVersion',
      'Throw-Failure "目标版本与当前版本相同；升级未开始。"',
      'Register-UpgradeRecoveryTask',
      'New-PrivateDirectory -Path $script:UpgradePath',
      'Write-UpgradeJournal',
    )
    assert.equal((prepare.match(/Get-InstalledVersion/g) ?? []).length, 1)
  })

  it('enforces and documents the 0 to 3600 verification window range', () => {
    const window = functionBody('Get-NonnegativeEnvironmentInteger')
    assertIncludesAll(window, ['$parsed -gt 3600'])
    assert.match(window, /Throw-Failure[^\n]*3600/)
    assertInOrder(window, '$parsed -gt 3600', 'return $parsed')
    assertIncludesAll(functionBody('Write-Usage'), ['DAEMON_VERIFY_TIMEOUT_SECONDS', 'DAEMON_VERIFY_STABLE_SECONDS', '0 to 3600'])
  })

  it('requires the exact SHA256 format produced by prepare-release.sh', () => {
    const download = functionBody('Get-ReleaseArchive')
    assert.ok(download.includes('$pattern = "\\A([0-9a-f]{64})  " + [regex]::Escape($asset) + "\\n\\z"'), download)
    assertIncludesNone(download, ['[0-9a-fA-F]{64}', '\\r?\\n'])
  })

  it('reports download, verify and version phases at the work actually running', () => {
    assertInOrder(functionBody('Invoke-InstallPreflight'), 'Get-ReleaseArchive', 'Assert-DownloadedArchive')
    assertInOrder(
      functionBody('Get-ReleaseArchive'),
      '$script:PhaseCode = "version"',
      'Assert-Version -Value $Version',
      '$script:PhaseCode = "download"',
      'Invoke-WebRequest -UseBasicParsing -Uri "$baseUri/$asset"',
      '$script:PhaseCode = "verify"',
      '$checksum = [IO.File]::ReadAllText($checksumPath)',
    )
    assert.ok(!scriptText().includes('$script:Phase ='), 'phase text global must not duplicate PhaseCode')
  })

  it('warns to stderr when the final snapshot cannot be read and restores previous state', () => {
    const snapshot = functionBody('Select-UpgradeRestoreSnapshot')
    assertInOrder(functionBody('Invoke-UpgradeRecovery'), 'Read-UpgradeRecoveryJournal', 'Select-UpgradeRestoreSnapshot')
    const finalBlock = snapshot.slice(snapshot.indexOf('$finalManifest ='))
    assert.match(
      finalBlock,
      /catch\s*\{\s*\[Console\]::Error\.WriteLine\([^\n]*警告[^\n]*\)\s*\$script:Upgrade\.StateDirectory = "previous-state"\s*\$script:Upgrade\.StateFiles = \$script:Upgrade\.InitialStateFiles\s*\}/,
    )
  })

  it('requires a fresh exact live marker and preserves process plus generation for 60 seconds', () => {
    const marker = functionBody('Read-ManagedLiveMarker')
    assertIncludesAll(marker, [
      '"managed-live"', 'Get-CimInstance -ClassName Win32_Process',
      '$nativeProcess.ExecutablePath', '$script:InstalledDaemon', '$processStarted',
      '$markerFile.Length -gt 256', '($now - $epoch) -gt 10',
    ])
    assertIncludesNone(marker, ['"ready"'])
    const verify = functionBody('Start-AndVerifyManagedUpgrade')
    assertIncludesAll(verify, [
      '$script:UpgradeReadyTimeoutSeconds', '$script:UpgradeStableSeconds',
      '$current.Pid -ne $identity.Pid', '$current.Generation -cne $identity.Generation',
      '$current.Version -cne $script:TargetVersion',
    ])
  })

  it('keeps the real lock state so a failed operation still cleans its staging', () => {
    const main = functionBody('Invoke-Main')
    assert.ok(!main.includes('$script:HelperHeld = $false'), 'the lock state must survive the catch')
    assert.ok(!scriptText().includes('$script:WorkOwned'), 'WorkOwned duplicates the real HelperHeld lock state')
    assertIncludesAll(main, [
      'if ($script:HelperHeld -and -not (Test-Path -LiteralPath $script:UpgradePath))',
      'Remove-WorkDirectory', 'Stop-InstallLockHelper',
    ])
    assertInOrder(functionBody('Complete-LockedSuccess'), 'Remove-WorkDirectory', 'Write-LastOperation -Result "succeeded"')
    assertIncludesAll(functionBody('Remove-WorkDirectory'), ['$script:CleanupFailed = $true'])
  })

  it('reports success only after cleanup and the diagnostic record succeed', () => {
    for (const name of ['Invoke-Install', 'Invoke-Update', 'Invoke-Uninstall']) {
      const body = functionBody(name)
      assert.doesNotMatch(body, /Write-(?:Host|Output)[^\n]*(?:完成|READY)/u, `${name} must not print success itself`)
      assert.ok(body.includes('$script:SuccessOutput'), `${name} must hand the success text to Invoke-Main`)
    }
    assertInOrder(functionBody('Invoke-Main'), 'if ($script:HelperHeld -and $Command -ne "recover") {', 'Complete-LockedSuccess -Code $code')
    const success = functionBody('Complete-LockedSuccess')
    assertInOrder(
      success,
      'if ($script:CleanupFailed) {',
      'if ($script:CardDeleted -and $Code -eq 0) {',
      'if (-not (Write-LastOperation -Result "succeeded" -ErrorCode $null)) {',
      'return 1',
    )
    assert.ok(!success.includes('$script:SuccessOutput'))
    assertInOrder(
      functionBody('Invoke-Main'),
      'Complete-LockedSuccess -Code $code',
      'Stop-InstallLockHelper',
      'Remove-ManagedTemporaryDirectory -Path $script:DownloadDirectory',
      'throw [System.InvalidOperationException]::new($failure)',
      'if ($code -eq 0 -and $null -ne $script:SuccessOutput) {',
      'foreach ($line in $script:SuccessOutput) { Write-Host $line }',
    )
  })

  it('records one bounded last-operation entry with fixed fields', () => {
    const body = functionBody('Write-LastOperation')
    assertIncludesAll(body, [
      'operationId = $script:OperationId',
      'type = $operationType',
      'targetVersion = $targetVersion',
      'phase = $script:PhaseCode',
      'result = $Result',
      'time = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()',
      'errorCode = $ErrorCode',
      '$json.Length -gt 4096',
      '[IO.File]::Replace',
      'return $false',
      'return $true',
    ])
    assertIncludesNone(body, ['token', 'ReadAllText($script:InstalledConfig'])
    assertIncludesAll(functionBody('Complete-LockedSuccess'), ['Write-LastOperation -Result "succeeded"'])
    assertIncludesAll(functionBody('Write-LockedFailureDiagnostics'), ['Write-LastOperation -Result "failed"'])
    assert.ok(functionBody('Write-LastOperation').includes('if (-not $script:HelperHeld) { return $false }'), 'last-operation.json writes stay under the held lock')
  })

  it('reports the current fixed phase in failure diagnostics', () => {
    const body = functionBody('Throw-Failure')
    assertIncludesAll(body, ['$script:PhaseCode', '[阶段 ${phase}]'])
    assertIncludesNone(body, ['$args', '$Command'])
  })

  it('uninstall takes the helper copy, stops and unregisters before removing the program', () => {
    assertInOrder(
      functionBody('Invoke-Uninstall'),
      'New-ManagementCopy -SourceRoot $script:InstalledLib',
      'Start-InstallLockHelper',
      'Stop-DaemonTaskAndWait',
      'Remove-Skills',
      'Unregister-ManagedDaemonTask',
      'Remove-Item -LiteralPath $script:InstalledLib -Recurse -Force',
      '配置、凭据与用户数据已保留。',
    )
    assertInOrder(functionBody('Unregister-ManagedDaemonTask'), 'Find-DaemonTask', 'Assert-ManagedTask -Task $task', 'Unregister-ScheduledTask')
    // An absent task reports success without deleting anything.
    const body = functionBody('Invoke-Uninstall')
    const absent = body.slice(0, body.indexOf('Assert-ManagedTask -Task $task'))
    assertIncludesAll(absent, ['$task = Find-DaemonTask', '未安装受管服务。配置、凭据与用户数据均已保留。', 'return 0'])
    assertIncludesNone(absent, ['Unregister-ScheduledTask', 'Remove-Item', 'Stop-ScheduledTask'])
  })

  it('removes skills through the link-safe deletion on every uninstall', () => {
    const body = functionBody('Remove-Skills')
    assertIncludesAll(body, ['Assert-PrivateDirectory -Path $script:EnvironmentRoot', 'Remove-CardDataItem -Item $skills'])
    assertIncludesNone(body, ['-Recurse', '$DeleteCardData'])
    assertInOrder(
      functionBody('Remove-CardDataItem'),
      '[IO.FileAttributes]::ReparsePoint',
      '[IO.Directory]::Delete($Item.FullName, $false)',
      'Get-ChildItem -LiteralPath $Item.FullName',
    )
  })

  it('status is read-only and distinguishes task state from health', () => {
    const body = functionBody('Invoke-Status')
    assertIncludesAll(body, ['Get-ScheduledTaskInfo', 'State -eq "Running"', 'task state is not gateway health', '$script:LastOperation', '-MaximumBytes 4096'])
    assertIncludesNone(body, ['Start-ScheduledTask', 'Stop-ScheduledTask', 'Register-ScheduledTask', 'Unregister-ScheduledTask', 'Remove-Item'])
  })

  it('keeps one explicit transaction state object without legacy duplicated globals', () => {
    assertIncludesAll(scriptText(), [
      '$script:Upgrade = [ordered]@{',
      'Directory = $null',
      'OldVersion = $null',
      'StateDirectory = "previous-state"',
      'RollbackApplied = $false',
      'RollbackOnline = $null',
      '$script:UpgradePath = Join-Path $script:WorkDirectory "managed-upgrade"',
    ])
    assertIncludesNone(scriptText(), [
      '$script:UpgradeTransaction',
      '$script:RollbackApplied',
      '$script:RollbackOnline',
      '$script:UpgradeOldVersion',
      '$script:UpgradeStateFiles',
      '$script:UpgradeInitialStateFiles',
      '$script:UpgradeStateDirectoryName',
    ])
    // Active transaction paths never fall back to the fixed path after completion.
    for (const name of ['Write-UpgradeJournal', 'Restore-UpgradeTransaction', 'Complete-UpgradeTransactionDirectory']) {
      const body = functionBody(name)
      assert.ok(body.includes('$script:Upgrade.Directory'), `${name} must use the explicit active transaction directory`)
      assert.ok(!body.includes('$script:UpgradePath'), `${name} must not write to the unbound fixed transaction path`)
    }
  })

  it('writes locked results only from the main lifecycle and never during status or recover', () => {
    const main = functionBody('Invoke-Main')
    assertInOrder(main, '"recover" { $code = Invoke-UpgradeRecovery }', '"status" { $code = Invoke-Status }')
    assert.ok(main.includes('if ($script:HelperHeld -and $Command -ne "recover") {'), 'recover never rewrites the caller result in main')
    assert.ok(main.includes('$failure = Write-LockedFailureDiagnostics -Failure $_.Exception.Message'), 'catch delegates under-lock rollback and diagnostics')
    assert.ok(main.includes('throw [System.InvalidOperationException]::new($failure)'), 'failures keep the non-zero throwing exit contract')
    assertIncludesAll(functionBody('Write-LockedFailureDiagnostics'), [
      'if (-not $script:HelperHeld) { return $Failure }',
      '$script:Upgrade.RollbackOnline = $false',
      'Complete-UpgradeRollback',
    ])
  })

  it('always cleans its temporary directories in the main finally', () => {
    const body = functionBody('Invoke-Main')
    assertIncludesAll(body, ['finally', 'Remove-ManagedTemporaryDirectory', '$script:ManagementDirectory', '$script:DownloadDirectory'])
    assert.ok(!body.includes('SilentlyContinue'))
  })

  it('downloads an explicit official release and validates the card using the staged binary', () => {
    assertIncludesAll(functionBody('Get-ReleaseArchive'), [
      '$asset = "kk-cli-$tag-windows-amd64.tar.gz"',
      'https://github.com/fengwk/kk-studio/releases/download/$tag',
      '[Net.SecurityProtocolType]::Tls12',
      'Get-FileHash',
      'New-PrivateDirectory',
      'Assert-Version',
    ])
    assertIncludesAll(functionBody('Invoke-DaemonCheck'), [
      '@("daemon", "check", $script:TargetSelector)',
      '$result.ExitCode -ne 0',
    ])
  })
})

test('Windows installer fails closed on missing archive members and directly launches the Daemon executable', () => {
  const archive = functionBody('Assert-DownloadedArchive')
  assertIncludesAll(archive, [
    'kk-cli.exe',
    'runtime\\code-server\\lib\\node.exe',
    'runtime\\code-server\\out\\node\\entry.js',
    'ide-extension\\extension.cjs',
    'runtime-manifest.json',
    'Invoke-NativeProcess -Executable $daemon -Arguments @("--version")',
  ])
  assertIncludesAll(functionBody('Start-InstallLockHelper'), [
    '$startInfo.FileName = $daemon',
    '"install-lock", "hold", $script:EnvironmentsRoot',
  ])
})
