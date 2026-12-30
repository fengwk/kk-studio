#Requires -Version 5.1
<#
.SYNOPSIS
Installs, updates, inspects or removes the kk-studio Environment Daemon of exactly one Studio
card for the current Windows user.

.DESCRIPTION
The canonical environment selector scopes the installation directory, the daemon and recovery tasks,
the operation lock and the staged work directory; two cards of the same user never share a service,
a program directory or an operation lock. The daemon runs as a per-user Scheduled Task while the
installing user is logged in. Its daemon task executes the bundled Daemon executable directly: no
cmd.exe, environment file or registry entry is created.
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Position = 0)]
    [ValidateSet("install", "update", "status", "uninstall", "help", "recover")]
    [string] $Command = "install",

    [AllowEmptyString()]
    [string] $Env,
    [AllowEmptyString()]
    [string] $Version,
    [AllowEmptyString()]
    [string] $Studio,
    [switch] $DeleteCardData
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$script:BindCode = $null
if (Test-Path Env:KK_STUDIO_BIND_CODE) {
    $script:BindCode = [string] $env:KK_STUDIO_BIND_CODE
    Remove-Item Env:KK_STUDIO_BIND_CODE
}

$script:InvocationParameters = @{}
foreach ($key in $PSBoundParameters.Keys) {
    $script:InvocationParameters[$key] = $PSBoundParameters[$key]
}

$script:ManagedBy = "scripts/daemon/install.ps1"
$script:InstallParameterNames = @("Env", "Version", "Studio")
$script:UpdateParameterNames = @("Env", "Version")
$script:UuidPattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\z"
$script:VersionPattern = "^[0-9A-Za-z._+-]{1,64}$"
$script:VerifyTimeoutSeconds = 30
$script:VerifyStableSeconds = 3
$script:UpgradeReadyTimeoutSeconds = 120
$script:UpgradeStableSeconds = 60
$script:UpgradePath = $null
$script:Upgrade = [ordered]@{
    Directory = $null
    OldVersion = $null
    StateFiles = @()
    InitialStateFiles = @()
    StateDirectory = "previous-state"
    RollbackApplied = $false
    RollbackOnline = $null
}
$script:PreserveManagedLive = $false
$script:PreserveManagedRecovery = $false
$script:HomePath = $null
$script:InstallRoot = $null
$script:EnvironmentsRoot = $null
$script:EnvironmentRoot = $null
$script:InstalledLib = $null
$script:InstalledDaemon = $null
$script:WorkDirectory = $null
$script:LastOperation = $null
$script:CurrentSid = $null
$script:TargetSelector = $null
$script:TargetVersion = $null
$script:StudioOrigin = $null
$script:TaskName = $null
$script:TaskDescription = $null
$script:RecoveryTaskName = $null
$script:RecoveryTaskDescription = $null
$script:InstallerScriptPath = $PSCommandPath
$script:DownloadedArchive = $null
$script:StagedLib = $null
$script:DownloadDirectory = $null
$script:ManagementDirectory = $null
$script:ResolvedReleaseTag = $null
$script:OperationId = $null
$script:PhaseCode = "input"
$script:HelperProcess = $null
$script:CardDeleted = $false
$script:HelperHeld = $false
$script:Published = $false
$script:StopAttempted = $false
$script:TaskResumed = $false
$script:TaskResumeFailure = $null
$script:CleanupFailed = $false
$script:LockReleaseFailed = $false
# 成功文案由命令填入、由 Invoke-Main 在清理与诊断记录都成功后输出。
$script:SuccessOutput = $null
function Write-Usage {
    @'
Usage: .\install.ps1 install -Env <deploymentUUID>.<environmentId> -Version <version> -Studio <origin>
       .\install.ps1 update -Env <deploymentUUID>.<environmentId> -Version <version>
       .\install.ps1 status -Env <deploymentUUID>.<environmentId>
       .\install.ps1 uninstall -Env <deploymentUUID>.<environmentId> [-DeleteCardData]
       .\install.ps1 recover -Env <deploymentUUID>.<environmentId>
       .\install.ps1 help

One Studio card is one installation. The -Env selector is a lowercase deployment UUID, a dot and
a canonical positive int64 environment number. Cards with the same number from different deployments
use separate directories and tasks. All local installation,
update, binding and uninstall operations are serialized by a single outer lock
(%USERPROFILE%\.kk-studio\environments\install.lock).

install binds this card to -Studio using KK_STUDIO_BIND_CODE before installing the program and task.
update replaces only the program and task definition after `kk-cli daemon check <deploymentUUID>.<environmentId>` validates the card.
The binding code is read once from the environment and passed to kk-cli only through standard input.
The official release must be named explicitly by -Version; no mutable "latest" release is resolved.

Fixed layout under %USERPROFILE%\.kk-studio\environments:
  install.lock (shared local operation lock)
  <selector>\: daemon.json, daemon.token, daemon.lock, lib, ide, .work,
  last-operation.json
Task: kk-cli-<current-user-SID>-<selector>

By default the already-bound card files remain in place; no credentials enter task arguments or environment variables.
The release archive bundles kk-cli and the code-server runtime.

Installation operations are serialized by a kernel lock (install.lock) held by a separate
temporary helper copy: no PID guessing, stale lock directory or loaded library is reused. A busy
card is reported, not waited on. If binding fails during reinstall, the installer tries to restart
only the service it stopped. Failures after successful binding do not restart the original service.
Updates keep one bounded, private program/configuration snapshot and durable phase record in .work
until 60 seconds of live READY on the exact target version, process and connection generation. A
separate per-user logon task runs recover for interrupted updates before the disabled daemon task starts;
it refuses a busy operation lock and lets Task Scheduler retry. A completed rollback records whether
old-code READY was proven online in the single bounded last-operation.json diagnostic record.

The task executes kk-cli.exe daemon start <deploymentUUID>.<environmentId> --runtime-dir <absolute distribution directory>.
Its working directory is the distribution directory for the bundled runtime resources. It uses AtLogOn, Interactive logon and Limited run level: only while this user is logged in.
Task Scheduler does not capture daemon stdout/stderr; task state is not connection health.
RestartCount/RestartInterval are best effort settings, not Windows Service/systemd supervision.

Uninstall stops and removes only this card's task, program and skills directory; configuration,
credentials and other user data remain by default. Pass -DeleteCardData to explicitly remove this
card's entire directory. It does not delete the Studio card.
Status exits 0 when Running, 1 when absent, 3 otherwise.
DAEMON_VERIFY_TIMEOUT_SECONDS=30 and DAEMON_VERIFY_STABLE_SECONDS=3 are integers in the range 0 to 3600.
'@ | Write-Host
}

function Throw-Failure {
    param(
        [Parameter(Mandatory = $true)][string] $Message,
        [ValidateSet("安装", "更新", "卸载")][string] $Action = "安装"
    )
    $next = if ($Action -eq "卸载") { "处理后，重新复制并执行卸载命令" } else { "修正后，重新复制并执行对应命令" }
    $phase = if ([string]::IsNullOrEmpty($script:PhaseCode)) { "unknown" } else { $script:PhaseCode }
    throw [System.InvalidOperationException]::new(
        "${Action}失败 [阶段 ${phase}]：${Message}`n下一步：按上面的原因${next}。"
    )
}

function Assert-NoControlCharacters {
    param(
        [AllowEmptyString()][string] $Value,
        [Parameter(Mandatory = $true)][string] $Name
    )
    if ($null -eq $Value -or $Value -match "[\x00-\x1F\x7F]") {
        Throw-Failure "$Name must not contain control characters"
    }
}

function Assert-RequiredValue {
    param(
        [AllowEmptyString()][string] $Value,
        [Parameter(Mandatory = $true)][string] $Name
    )
    if ([string]::IsNullOrEmpty($Value)) {
        Throw-Failure "$Name is required"
    }
    Assert-NoControlCharacters -Value $Value -Name $Name
}

function Assert-EnvSelector {
    param([AllowEmptyString()][string] $Value)
    Assert-RequiredValue -Value $Value -Name "-Env"
    $parts = $Value.Split('.')
    $number = 0L
    if ($parts.Length -ne 2 -or $parts[0] -cnotmatch $script:UuidPattern -or
        $parts[1] -cnotmatch '^[1-9][0-9]{0,18}\z' -or -not [long]::TryParse($parts[1], [ref] $number)) {
        Throw-Failure "-Env must be a canonical lowercase UUID followed by a dot and positive int64 environmentId (value not echoed)"
    }
    $script:TargetSelector = $Value
}

function Assert-ReleaseTag {
    param([AllowEmptyString()][string] $Tag)
    if ($Tag -cnotmatch "\Av[0-9A-Za-z._+-]{1,64}\z") {
        Throw-Failure "invalid release tag"
    }
}

function Assert-Version {
    param([AllowEmptyString()][string] $Value)
    Assert-RequiredValue -Value $Value -Name "-Version"
    if ($Value -cnotmatch $script:VersionPattern) {
        Throw-Failure "invalid version"
    }
    Assert-ReleaseTag -Tag "v$Value"
    $script:TargetVersion = $Value
}

function Assert-AbsoluteWindowsPath {
    param(
        [AllowEmptyString()][string] $Value,
        [Parameter(Mandatory = $true)][string] $Name
    )
    Assert-RequiredValue -Value $Value -Name $Name
    $drivePath = $Value -match "^[A-Za-z]:[\\/]"
    $uncPath = $Value -match "^\\\\[^\\/]+[\\/][^\\/]+(?:[\\/]|$)"
    if (-not $drivePath -and -not $uncPath) {
        Throw-Failure "$Name must be an absolute drive or UNC path"
    }
}

function Convert-AccountNameToSid {
    param([Parameter(Mandatory = $true)][string] $AccountName)
    if ($AccountName -match "^S-[0-9]+(?:-[0-9]+)+$") {
        return ([System.Security.Principal.SecurityIdentifier]::new(
            $AccountName
        )).Value
    }
    $account = [System.Security.Principal.NTAccount]::new($AccountName)
    return $account.Translate([System.Security.Principal.SecurityIdentifier]).Value
}

function Assert-PrivateFile {
    param(
        [AllowEmptyString()][string] $Path,
        [Parameter(Mandatory = $true)][string] $ExpectedOwnerSid,
        [string] $Name = "managed file",
        [long] $MaximumBytes = 536870912,
        [switch] $ProgramChild
    )
    Assert-AbsoluteWindowsPath -Value $Path -Name "$Name"
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        Throw-Failure "$Name must be an existing regular file"
    }

    Assert-NoReparseAncestors -Path $Path
    $item = Get-Item -LiteralPath $Path -Force
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        Throw-Failure "$Name must not be a reparse point"
    }
    if ((-not $ProgramChild -and $item.Length -eq 0) -or $item.Length -gt $MaximumBytes) {
        Throw-Failure "$Name must be nonempty and bounded"
    }

    # Metadata only: token bytes are never opened or read.
    $acl = Get-Acl -LiteralPath $item.FullName
    $ownerSid = Convert-AccountNameToSid -AccountName $acl.Owner
    if ($ownerSid -ne $ExpectedOwnerSid) {
        Throw-Failure "$Name must be owned by the current user"
    }
    if (-not $ProgramChild -and -not $acl.AreAccessRulesProtected) {
        Throw-Failure "$Name ACL inheritance must be disabled"
    }

    $currentUserCanRead = $false
    $rules = $acl.GetAccessRules(
        $true,
        $true,
        [System.Security.Principal.SecurityIdentifier]
    )
    foreach ($rule in $rules) {
        $ruleSid = $rule.IdentityReference.Value
        if ($rule.AccessControlType -eq
            [System.Security.AccessControl.AccessControlType]::Allow) {
            if ($ruleSid -ne $ExpectedOwnerSid) {
                Throw-Failure "$Name must not grant access to another SID"
            }
            if (($rule.FileSystemRights -band
                [System.Security.AccessControl.FileSystemRights]::ReadData) -ne 0) {
                $currentUserCanRead = $true
            }
        }
        elseif (($rule.FileSystemRights -band
            [System.Security.AccessControl.FileSystemRights]::ReadData) -ne 0) {
            Throw-Failure "$Name must not contain a deny-read ACE"
        }
    }
    if (-not $currentUserCanRead) {
        Throw-Failure "$Name must be readable by its owner"
    }
    return $item.FullName
}

function Assert-NoReparseAncestors {
    param([Parameter(Mandatory = $true)][string] $Path)
    $candidate = [IO.Path]::GetFullPath($Path)
    while (-not [string]::IsNullOrEmpty($candidate)) {
        if (Test-Path -LiteralPath $candidate) {
            $item = Get-Item -LiteralPath $candidate -Force
            if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                Throw-Failure "managed storage must not traverse a reparse point"
            }
        }
        $candidate = Split-Path -Parent $candidate
    }
}

function New-PrivateAcl {
    param([switch] $Directory)
    $owner = [System.Security.Principal.SecurityIdentifier]::new($script:CurrentSid)
    $acl = if ($Directory) {
        [System.Security.AccessControl.DirectorySecurity]::new()
    } else {
        [System.Security.AccessControl.FileSecurity]::new()
    }
    $acl.SetOwner($owner)
    $acl.SetAccessRuleProtection($true, $false)
    $rule = if ($Directory) {
        [System.Security.AccessControl.FileSystemAccessRule]::new(
            $owner, [System.Security.AccessControl.FileSystemRights]::FullControl,
            [System.Security.AccessControl.InheritanceFlags]"ContainerInherit, ObjectInherit",
            [System.Security.AccessControl.PropagationFlags]::None,
            [System.Security.AccessControl.AccessControlType]::Allow
        )
    } else {
        [System.Security.AccessControl.FileSystemAccessRule]::new(
            $owner, [System.Security.AccessControl.FileSystemRights]::FullControl,
            [System.Security.AccessControl.AccessControlType]::Allow
        )
    }
    $acl.AddAccessRule($rule)
    return $acl
}

function Assert-PrivateDirectory {
    param([Parameter(Mandatory = $true)][string] $Path, [switch] $ProgramChild)
    Assert-NoReparseAncestors -Path $Path
    if (-not (Test-Path -LiteralPath $Path -PathType Container)) {
        Throw-Failure "managed storage must be a directory"
    }
    $acl = Get-Acl -LiteralPath $Path
    if ((Convert-AccountNameToSid -AccountName $acl.Owner) -ne $script:CurrentSid -or
        (-not $ProgramChild -and -not $acl.AreAccessRulesProtected)) {
        Throw-Failure "managed directory must be current-user owned with protected ACL inheritance"
    }
    if (-not $ProgramChild) {
        # Match the native directory check exactly: one explicit full-control owner grant,
        # either directory-only (Go) or inherited by children (installer).
        $descriptor = [Security.AccessControl.RawSecurityDescriptor]::new($acl.GetSecurityDescriptorBinaryForm(), 0)
        $dacl = $descriptor.DiscretionaryAcl
        if ($null -eq $dacl -or $dacl.Count -ne 1) {
            Throw-Failure "managed directory ACL must contain exactly one owner grant"
        }
        $ace = $dacl[0]
        if ($ace.AceType -ne [Security.AccessControl.AceType]::AccessAllowed -or
            ($ace.AceFlags -ne [Security.AccessControl.AceFlags]::None -and
             $ace.AceFlags -ne [Security.AccessControl.AceFlags]"ContainerInherit, ObjectInherit") -or
            $ace.AccessMask -ne [int][Security.AccessControl.FileSystemRights]::FullControl -or
            $ace.SecurityIdentifier.Value -ne $script:CurrentSid) {
            Throw-Failure "managed directory ACL must grant full control only to its owner"
        }
        return
    }
    $canWrite = $false
    foreach ($rule in $acl.GetAccessRules(
        $true, $true, [System.Security.Principal.SecurityIdentifier]
    )) {
        if ($rule.AccessControlType -eq
            [System.Security.AccessControl.AccessControlType]::Allow) {
            if ($rule.IdentityReference.Value -ne $script:CurrentSid) {
                Throw-Failure "managed directory must not grant access to another SID"
            }
            if (($rule.FileSystemRights -band
                [System.Security.AccessControl.FileSystemRights]::WriteData) -ne 0) {
                $canWrite = $true
            }
        } else {
            Throw-Failure "managed directory must not contain deny ACEs"
        }
    }
    if (-not $canWrite) {
        Throw-Failure "managed directory must be writable by its owner"
    }
}

function New-PrivateDirectory {
    param([Parameter(Mandatory = $true)][string] $Path)
    Assert-NoReparseAncestors -Path $Path
    if (-not (Test-Path -LiteralPath $Path)) {
        New-Item -ItemType Directory -Path $Path | Out-Null
        Set-Acl -LiteralPath $Path -AclObject (New-PrivateAcl -Directory)
    }
    Assert-PrivateDirectory -Path $Path
}

function Copy-PrivateFile {
    param([string] $Source, [string] $Destination)
    Assert-PrivateDirectory -Path (Split-Path -Parent $Destination)
    # CreateNew prevents accidental replacement. Set the private ACL before copying any bytes.
    $stream = [IO.File]::Open($Destination, [IO.FileMode]::CreateNew)
    $stream.Dispose()
    Set-Acl -LiteralPath $Destination -AclObject (New-PrivateAcl)
    [IO.File]::Copy($Source, $Destination, $true)
    $stream = [IO.File]::Open($Destination, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::Read)
    try { $stream.Flush($true) } finally { $stream.Dispose() }
    $null = Assert-PrivateFile -Path $Destination -ExpectedOwnerSid $script:CurrentSid
}

function Publish-PrivateFile {
    param([string] $Source, [string] $Destination)
    $parent = Split-Path -Parent $Destination
    Assert-PrivateDirectory -Path $parent
    $temporary = Join-Path $parent (".publish-" + [Guid]::NewGuid().ToString("N"))
    try {
        Copy-PrivateFile -Source $Source -Destination $temporary
        if (Test-Path -LiteralPath $Destination) {
            $null = Assert-PrivateFile -Path $Destination -ExpectedOwnerSid $script:CurrentSid
            [IO.File]::Replace($temporary, $Destination, [NullString]::Value)
        } else {
            [IO.File]::Move($temporary, $Destination)
        }
        $null = Assert-PrivateFile -Path $Destination -ExpectedOwnerSid $script:CurrentSid
    }
    finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
}

function ConvertTo-PowerShellLiteral {
    param([Parameter(Mandatory = $true)][string] $Value)
    return "'" + $Value.Replace("'", "''") + "'"
}

function Get-NonnegativeEnvironmentInteger {
    param(
        [Parameter(Mandatory = $true)][string] $Name,
        [Parameter(Mandatory = $true)][int] $DefaultValue
    )
    $value = [Environment]::GetEnvironmentVariable($Name, "Process")
    if ([string]::IsNullOrEmpty($value)) {
        return $DefaultValue
    }
    if ($value -notmatch "^[0-9]+$") {
        Throw-Failure "$Name must be a non-negative decimal integer in the range 0 to 3600: $value"
    }
    $parsed = 0
    if (-not [int]::TryParse($value, [ref] $parsed) -or $parsed -gt 3600) {
        Throw-Failure "$Name must be in the range 0 to 3600: $value"
    }
    return $parsed
}

function Assert-WindowsHost {
    if ($env:OS -ne "Windows_NT") {
        Throw-Failure "scripts/daemon/install.ps1 supports Windows only"
    }
}

function Assert-ScheduledTasksAvailable {
    foreach ($name in @(
        "Get-ScheduledTask",
        "Get-ScheduledTaskInfo",
        "New-ScheduledTask",
        "New-ScheduledTaskAction",
        "New-ScheduledTaskPrincipal",
        "New-ScheduledTaskSettingsSet",
        "New-ScheduledTaskTrigger",
        "Register-ScheduledTask",
        "Start-ScheduledTask",
        "Stop-ScheduledTask",
        "Unregister-ScheduledTask",
        "Disable-ScheduledTask",
        "Enable-ScheduledTask"
    )) {
        if ($null -eq (Get-Command $name -ErrorAction SilentlyContinue)) {
            Throw-Failure "required ScheduledTasks command is unavailable: $name"
        }
    }
}

function Initialize-HostContext {
    Assert-WindowsHost
    $script:VerifyTimeoutSeconds = Get-NonnegativeEnvironmentInteger `
        -Name "DAEMON_VERIFY_TIMEOUT_SECONDS" -DefaultValue 30
    $script:VerifyStableSeconds = Get-NonnegativeEnvironmentInteger `
        -Name "DAEMON_VERIFY_STABLE_SECONDS" -DefaultValue 3

    $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent()
    if ($null -eq $identity.User) {
        Throw-Failure "cannot resolve the current Windows user SID"
    }
    $script:CurrentSid = $identity.User.Value
    Assert-EnvSelector -Value $Env
    # 在线更新作业传入自己的 operationId，使固定 last-operation.json 能与发起它的控制命令对应；
    # 非法值忽略，人工命令始终使用本地生成的身份。
    $script:OperationId = [Guid]::NewGuid().ToString()
    if (-not [string]::IsNullOrEmpty($env:KK_STUDIO_UPDATE_OPERATION_ID) -and
        $env:KK_STUDIO_UPDATE_OPERATION_ID -cmatch $script:UuidPattern) {
        $script:OperationId = $env:KK_STUDIO_UPDATE_OPERATION_ID
    }
    $script:TaskName =
        "kk-cli-$($script:CurrentSid)-$($script:TargetSelector)"
    $script:TaskDescription =
        "Managed by $($script:ManagedBy); ownerSid=$($script:CurrentSid); selector=$($script:TargetSelector)"
    $script:RecoveryTaskName =
        "kk-cli-upgrade-recovery-$($script:CurrentSid)-$($script:TargetSelector)"
    $script:RecoveryTaskDescription =
        "Managed by $($script:ManagedBy) recovery; ownerSid=$($script:CurrentSid); selector=$($script:TargetSelector)"

    $script:HomePath =
        [Environment]::GetFolderPath([Environment+SpecialFolder]::UserProfile)
    Assert-AbsoluteWindowsPath -Value $script:HomePath -Name "current user profile"
    $script:InstallRoot = Join-Path $script:HomePath ".kk-studio"
    $script:EnvironmentsRoot = Join-Path $script:InstallRoot "environments"
    $script:EnvironmentRoot = Join-Path $script:EnvironmentsRoot $script:TargetSelector
    $script:InstalledLib = Join-Path $script:EnvironmentRoot "lib"
    $script:InstalledDaemon = Join-Path $script:InstalledLib "kk-cli.exe"
    $script:WorkDirectory = Join-Path $script:EnvironmentRoot ".work"
    $script:UpgradePath = Join-Path $script:WorkDirectory "managed-upgrade"
    $script:LastOperation = Join-Path $script:EnvironmentRoot "last-operation.json"
    Assert-ScheduledTasksAvailable
}

function Invoke-NativeProcess {
    param(
        [Parameter(Mandatory = $true)][string] $Executable,
        [Parameter(Mandatory = $true)]
        [AllowEmptyCollection()]
        [AllowEmptyString()]
        [string[]] $Arguments,
        [AllowEmptyString()][string] $WorkingDirectory
    )
    # Native stderr is data, not a PowerShell error record (notably on PS 5.1).
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $Executable
    $startInfo.Arguments = ConvertTo-WindowsCommandLine -Arguments $Arguments
    if (-not [string]::IsNullOrEmpty($WorkingDirectory)) {
        # Set natively, so a non-ASCII or spaced directory never enters a command line.
        $startInfo.WorkingDirectory = $WorkingDirectory
    }
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) {
            Throw-Failure "cannot start $Executable"
        }
        # Drain both pipes concurrently before waiting, including output larger than a pipe buffer.
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $process.WaitForExit()
        return [pscustomobject] @{
            Stdout = $stdout.GetAwaiter().GetResult()
            Stderr = $stderr.GetAwaiter().GetResult()
            ExitCode = $process.ExitCode
        }
    }
    finally {
        $process.Dispose()
    }
}

function Assert-ManagedLayout {
    param([bool] $HasTask)
    if (-not $HasTask -and (Test-Path -LiteralPath $script:InstalledLib)) {
        Throw-Failure ("拒绝覆盖无受管任务的程序目录（$($script:InstalledLib)）。未自动回滚，未知文件未变更。" +
            "`n检查：Get-ChildItem -LiteralPath $($script:EnvironmentRoot)")
    }
    foreach ($directory in @($script:InstallRoot, $script:EnvironmentsRoot,
        $script:EnvironmentRoot, $script:InstalledLib, $script:WorkDirectory)) {
        Assert-NoReparseAncestors -Path $directory
        if (Test-Path -LiteralPath $directory) { Assert-PrivateDirectory -Path $directory }
    }
    if (Test-Path -LiteralPath $script:LastOperation) {
        $null = Assert-PrivateFile -Path $script:LastOperation -ExpectedOwnerSid $script:CurrentSid
    }
}

function ConvertTo-WindowsCommandLineArgument {
    param(
        [Parameter(Mandatory = $true)]
        [AllowEmptyString()]
        [string] $Argument
    )
    # Always quote. The Scheduled Task argument string and the independently generated update
    # script must match exactly, and an unquoted bypass would diverge on spaces or metacharacters.
    $builder = [Text.StringBuilder]::new()
    [void] $builder.Append('"')
    $backslashes = 0
    foreach ($character in $Argument.ToCharArray()) {
        if ($character -eq '\') {
            $backslashes++
            continue
        }
        if ($character -eq '"') {
            if ($backslashes -gt 0) {
                [void] $builder.Append([char] '\', (2 * $backslashes))
            }
            [void] $builder.Append('\')
            [void] $builder.Append('"')
            $backslashes = 0
            continue
        }
        if ($backslashes -gt 0) {
            [void] $builder.Append([char] '\', $backslashes)
            $backslashes = 0
        }
        [void] $builder.Append($character)
    }
    if ($backslashes -gt 0) {
        [void] $builder.Append([char] '\', (2 * $backslashes))
    }
    [void] $builder.Append('"')
    return $builder.ToString()
}

function ConvertTo-WindowsCommandLine {
    param(
        [Parameter(Mandatory = $true)]
        [AllowEmptyCollection()]
        [AllowEmptyString()]
        [string[]] $Arguments
    )
    $serialized = foreach ($argument in $Arguments) {
        ConvertTo-WindowsCommandLineArgument -Argument $argument
    }
    return ($serialized -join " ")
}

function New-DaemonArgumentList {
    # The daemon resolves the existing bound card and its runtime resources from an explicit distribution path.
    return @("daemon", "start", $script:TargetSelector, "--runtime-dir", $script:InstalledLib)
}

function New-DaemonScheduledTaskDefinition {
    param(
        [Parameter(Mandatory = $true)][string] $DaemonExecutable,
        [Parameter(Mandatory = $true)][string[]] $DaemonArguments,
        [Parameter(Mandatory = $true)][string] $WorkingDirectory,
        [Parameter(Mandatory = $true)][string] $UserSid,
        [Parameter(Mandatory = $true)][string] $Description
    )
    $serializedArguments =
        ConvertTo-WindowsCommandLine -Arguments $DaemonArguments
    $action = New-ScheduledTaskAction -Execute $DaemonExecutable `
        -Argument $serializedArguments -WorkingDirectory $WorkingDirectory
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $UserSid
    $principal = New-ScheduledTaskPrincipal -UserId $UserSid `
        -LogonType Interactive -RunLevel Limited
    $settings = New-ScheduledTaskSettingsSet `
        -ExecutionTimeLimit ([TimeSpan]::Zero) `
        -AllowStartIfOnBatteries `
        -DontStopIfGoingOnBatteries `
        -MultipleInstances IgnoreNew `
        -RestartCount 3 `
        -RestartInterval (New-TimeSpan -Minutes 1)
    return New-ScheduledTask -Action $action -Trigger $trigger `
        -Principal $principal -Settings $settings -Description $Description
}

function Find-DaemonTask {
    # A filtered Get-ScheduledTask query reports a missing task as an error. Enumerate first so
    # absence is represented by $null while genuine scheduler/CIM failures still terminate.
    return Get-ScheduledTask -ErrorAction Stop |
        Where-Object {
            $_.TaskPath -eq "\" -and $_.TaskName -eq $script:TaskName
        } |
        Select-Object -First 1
}

function Assert-ManagedTask {
    param([Parameter(Mandatory = $true)] $Task)
    # 所有权同时核对当前用户、卡片选择器（精确描述）与本卡片的受管程序/配置路径；
    # 同名但指向其它程序的任务一律拒绝，且绝不改写它。真实 CIM 任务只有 Actions 数组，
    # 必须恰好一项，Principal.UserId 也必须解析为当前用户 SID。
    $actions = @()
    $actionsProperty = $Task.PSObject.Properties['Actions']
    if ($null -ne $actionsProperty -and $null -ne $actionsProperty.Value) {
        $actions = @($actionsProperty.Value)
    }
    $foreign = $Task.TaskName -ne $script:TaskName -or
        $Task.Description -ne $script:TaskDescription
    if (-not $foreign) {
        if ($actions.Count -ne 1 -or $null -eq $actions[0]) {
            $foreign = $true
        }
        else {
            $action = $actions[0]
            $execute = [string] $action.Execute
            $arguments = [string] $action.Arguments
            $workingDirectory = [string] $action.WorkingDirectory
            $expectedArguments = ConvertTo-WindowsCommandLine -Arguments (New-DaemonArgumentList)
            if (-not $execute.Equals($script:InstalledDaemon, [StringComparison]::OrdinalIgnoreCase) -or
                -not $arguments.Equals($expectedArguments, [StringComparison]::Ordinal) -or
                -not $workingDirectory.Equals($script:InstalledLib, [StringComparison]::OrdinalIgnoreCase)) {
                $foreign = $true
            }
        }
    }
    if (-not $foreign) {
        $principal = $null
        $principalProperty = $Task.PSObject.Properties['Principal']
        if ($null -ne $principalProperty) { $principal = $principalProperty.Value }
        $principalUserId = $null
        if ($null -ne $principal) {
            $userIdProperty = $principal.PSObject.Properties['UserId']
            if ($null -ne $userIdProperty) { $principalUserId = [string] $userIdProperty.Value }
        }
        $principalSid = $null
        if (-not [string]::IsNullOrEmpty($principalUserId)) {
            try {
                $principalSid = Convert-AccountNameToSid -AccountName $principalUserId
            }
            catch {
                $principalSid = $null
            }
        }
        if ($principalSid -ne $script:CurrentSid) { $foreign = $true }
    }
    if ($foreign) {
        $name = ConvertTo-PowerShellLiteral -Value $script:TaskName
        Throw-Failure ("拒绝操作非受管计划任务 \$($script:TaskName)（缺少精确所有权标记）。未自动回滚，未知文件未变更。" +
            "`n检查：Get-ScheduledTask -TaskName $name -TaskPath '\' | Format-List TaskName, State, Description" +
            "`n不要伪造所有权标记，也不要删除未知程序或数据。")
    }
}

function Unregister-ManagedDaemonTask {
    $task = Find-DaemonTask
    if ($null -eq $task) { return }
    Assert-ManagedTask -Task $task
    Unregister-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -Confirm:$false
}

function Get-RequiredManagedTask {
    $task = Find-DaemonTask
    if ($null -eq $task) {
        Throw-Failure "no managed installation found: $($script:TaskName)"
    }
    Assert-ManagedTask -Task $task
    return $task
}

function Wait-TaskNotRunning {
    for ($attempt = 0; $attempt -le $script:VerifyTimeoutSeconds; $attempt++) {
        $task = Find-DaemonTask
        if ($null -eq $task) {
            return
        }
        Assert-ManagedTask -Task $task
        if ([string] $task.State -notin @("Running", "Queued")) {
            return
        }
        if ($attempt -lt $script:VerifyTimeoutSeconds) {
            Start-Sleep -Seconds 1
        }
    }
    Throw-Failure "$($script:TaskName) 停止后仍在运行，未替换任何受管文件。" -Action "安装"
}

function Stop-DaemonTaskIfRunning {
    param([AllowNull()] $Task)
    # Refresh after potentially long preflight checks. A task replaced by another owner during the
    # preflight must never be stopped or overwritten based on the stale object passed by the caller.
    $Task = Find-DaemonTask
    if ($null -eq $Task) {
        return
    }
    Assert-ManagedTask -Task $Task
    if ([string] $Task.State -in @("Running", "Queued")) {
        $script:StopAttempted = $true
        Stop-ScheduledTask -TaskName $script:TaskName -TaskPath "\"
        Wait-TaskNotRunning
    }
}

function Resume-StoppedDaemonTask {
    if (-not $script:StopAttempted) {
        return
    }
    try {
        Start-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -ErrorAction Stop
        $script:TaskResumed = $true
    }
    catch {
        $script:TaskResumeFailure = $_.Exception.Message
    }
}

function Start-AndVerifyDaemonTask {
    param([switch] $WaitForReady)
    $receipt = Join-Path $script:WorkDirectory "ready"
    $task = Get-RequiredManagedTask
    Start-ScheduledTask -TaskName $script:TaskName -TaskPath "\"
    for ($attempt = 0; $attempt -le $script:VerifyTimeoutSeconds; $attempt++) {
        $task = Get-RequiredManagedTask
        $running = $null -ne $task -and [string] $task.State -eq "Running"
        if ($running -and (-not $WaitForReady -or (Test-Path -LiteralPath $receipt -PathType Leaf))) {
            for ($stable = 0; $stable -lt $script:VerifyStableSeconds; $stable++) {
                Start-Sleep -Seconds 1
                $task = Find-DaemonTask
                if ($null -eq $task -or [string] $task.State -ne "Running") {
                    Throw-Failure (
                        "服务启动失败：$($script:TaskName) 启动后未持续运行 $($script:VerifyStableSeconds) 秒。"
                    )
                }
                Assert-ManagedTask -Task $task
            }
            return
        }
        if ($attempt -lt $script:VerifyTimeoutSeconds) {
            Start-Sleep -Seconds 1
        }
    }
    if ($WaitForReady -and $running) {
        Throw-Failure "尚未确认连接到 Studio。请检查目标电脑到 Studio 的网络和环境配置。"
    }
    Throw-Failure "服务启动失败：$($script:TaskName) 启动后未进入 Running。"
}

function Read-ManagedLiveMarker {
    $path = Join-Path $script:WorkDirectory "managed-live"
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return $null }
    try {
        $markerFile = Get-Item -LiteralPath $path -Force -ErrorAction Stop
        if ($markerFile.Length -le 0 -or $markerFile.Length -gt 256 -or
            ($markerFile.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            return $null
        }
        $line = [IO.File]::ReadAllText($path, [Text.Encoding]::UTF8)
    }
    catch [IO.IOException] {
        return $null
    }
    if ($line -notmatch '\A([^\s]+) ([1-9][0-9]*) ([^\s]+) ([0-9]{1,12})(?:\r?\n)?\z') { return $null }
    [long]$epoch = 0
    if (-not [long]::TryParse($Matches[4], [ref]$epoch)) { return $null }
    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    if ($epoch -gt $now -or ($now - $epoch) -gt 10) { return $null }
    [int]$pidValue = 0
    if (-not [int]::TryParse($Matches[2], [ref]$pidValue)) { return $null }
    try {
        $nativeProcess = Get-CimInstance -ClassName Win32_Process `
            -Filter ("ProcessId = " + $pidValue) -ErrorAction Stop
    }
    catch {
        return $null
    }
    if ($null -eq $nativeProcess -or [string]::IsNullOrEmpty([string]$nativeProcess.ExecutablePath)) {
        return $null
    }
    try {
        $imagePath = [IO.Path]::GetFullPath([string]$nativeProcess.ExecutablePath)
        $expectedImagePath = [IO.Path]::GetFullPath($script:InstalledDaemon)
        if (-not $imagePath.Equals($expectedImagePath, [StringComparison]::OrdinalIgnoreCase)) {
            return $null
        }
        $process = Get-Process -Id $pidValue -ErrorAction Stop
        if ($process.HasExited) { return $null }
        $processStarted = [DateTimeOffset]::new($process.StartTime.ToUniversalTime()).ToUnixTimeSeconds()
    }
    catch {
        return $null
    }
    if ($epoch -lt $processStarted) { return $null }
    return [pscustomobject]@{ Version = $Matches[1]; Pid = $pidValue; Generation = $Matches[3]; Epoch = $epoch }
}

function Start-AndVerifyManagedUpgrade {
    $null = Get-RequiredManagedTask
    Start-ScheduledTask -TaskName $script:TaskName -TaskPath "\"
    $deadline = [DateTime]::UtcNow.AddSeconds($script:UpgradeReadyTimeoutSeconds)
    $identity = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        $marker = Read-ManagedLiveMarker
        if ($null -ne $marker -and $marker.Version -ceq $script:TargetVersion) { $identity = $marker; break }
        Start-Sleep -Seconds 1
    }
    if ($null -eq $identity) { Throw-Failure "更新版本未在 120 秒内确认当前 READY 连接。" }
    $stableUntil = [DateTimeOffset]::UtcNow.AddSeconds($script:UpgradeStableSeconds)
    $finalProofDeadline = $stableUntil.AddSeconds(10)
    while ([DateTimeOffset]::UtcNow -lt $finalProofDeadline) {
        Start-Sleep -Seconds 1
        $current = Read-ManagedLiveMarker
        $task = Get-RequiredManagedTask
        if ($null -eq $current -or $current.Version -cne $script:TargetVersion -or
            $current.Pid -ne $identity.Pid -or $current.Generation -cne $identity.Generation -or
            [string]$task.State -ne "Running") {
            Throw-Failure "更新版本未保持同一进程与连接代次 READY 60 秒。"
        }
        if ([DateTimeOffset]::UtcNow -ge $stableUntil -and $current.Epoch -ge $stableUntil.ToUnixTimeSeconds()) { return }
    }
    Throw-Failure "观察窗口结束时未收到同一连接代次的新确认。"
}

function Assert-OptionSet {
    param(
        [Parameter(Mandatory = $true)][string] $ForCommand,
        [Parameter(Mandatory = $true)][AllowEmptyCollection()][string[]] $Allowed
    )
    foreach ($name in ($script:InstallParameterNames + "DeleteCardData")) {
        if ($script:InvocationParameters.ContainsKey($name) -and $Allowed -notcontains $name) {
            Throw-Failure "$ForCommand does not accept -$name"
        }
    }
}

function Invoke-DaemonCheck {
    param([Parameter(Mandatory = $true)][string] $StagedLib)
    $daemon = Join-Path $StagedLib "kk-cli.exe"
    $result = Invoke-NativeProcess -Executable $daemon `
        -Arguments @("daemon", "check", $script:TargetSelector) `
        -WorkingDirectory $StagedLib
    if ($result.ExitCode -ne 0) {
        Throw-Failure "kk-cli daemon check $($script:TargetSelector) failed; the existing service and program are unchanged."
    }
}

function Assert-InstallBindingInputs {
    if ([string]::IsNullOrEmpty($script:BindCode)) {
        Throw-Failure "缺少安装凭据。请在 Studio 中复制完整的安装命令后重新运行。"
    }
    if ($script:BindCode -match '[\x00-\x1F\x7F]' -or [Text.Encoding]::UTF8.GetByteCount($script:BindCode) -gt 4096) {
        Throw-Failure "安装凭据格式无效。请在 Studio 中复制完整的安装命令后重新运行。"
    }
    if ($Studio -cnotmatch '\Ahttps?://[^/?#@\s\p{Cc}]+/?\z') {
        Throw-Failure "-Studio 必须是 Studio 的地址，例如 https://studio.example.com。"
    }
    $script:StudioOrigin = $Studio
}

function Invoke-DaemonBind {
    param([Parameter(Mandatory = $true)][string] $StagedLib)
    $bindCode = $script:BindCode
    $daemon = Join-Path $StagedLib "kk-cli.exe"
    $bindArgs = @(
        "daemon", "bind", "--studio", $script:StudioOrigin,
        "--env", $script:TargetSelector)
    if ($script:HelperHeld) {
        $bindArgs += "--install-lock-held"
    }
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $daemon
    $startInfo.Arguments = ConvertTo-WindowsCommandLine -Arguments $bindArgs
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.StandardOutputEncoding = [Text.Encoding]::UTF8
    $startInfo.StandardErrorEncoding = [Text.Encoding]::UTF8
    [void] $startInfo.EnvironmentVariables.Remove("KK_STUDIO_BIND_CODE")
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) {
            Throw-Failure "无法启动 kk-cli 绑定环境。请检查下载的安装程序后重试。"
        }
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        # Bypass the console encoding and write one UTF-8 line without a BOM.
        $inputStream = $process.StandardInput.BaseStream
        $line = [Text.Encoding]::UTF8.GetBytes("$bindCode`n")
        try {
            $inputStream.Write($line, 0, $line.Length)
        }
        catch [IO.IOException] {
            # kk-cli can reject the card before reading stdin. Preserve its diagnostic.
        }
        finally {
            $inputStream.Close()
        }
        $process.WaitForExit()
        $stdoutText = $stdout.GetAwaiter().GetResult()
        $stderrText = $stderr.GetAwaiter().GetResult()
        $exitCode = $process.ExitCode
    }
    finally {
        $script:BindCode = $null
        $process.Dispose()
    }
    if ($exitCode -eq 0) { return }
    $errorText = if ([string]::IsNullOrEmpty($stderrText)) { $stdoutText } else { $stderrText }
    $invalidBindingCode = $errorText -match "BIND_CODE_INVALID"
    $errorLine = ($errorText -split "`r?`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -First 1)
    if (-not [string]::IsNullOrEmpty($errorLine)) {
        $errorLine = ($errorLine -replace '[\x00-\x1F\x7F]', '').Replace($bindCode, "[已脱敏]")
    }
    $bindCode = $null
    if ($invalidBindingCode) {
        Throw-Failure "安装命令已失效（已使用、已过期或已被新复制的命令取代），请在 Studio 中重新复制安装命令后运行。"
    }
    if ([string]::IsNullOrEmpty($errorLine)) {
        $errorLine = "kk-cli 未提供错误详情。"
    }
    Throw-Failure "无法与 Studio 完成连接。请确认这台电脑可以访问 $($script:StudioOrigin) 后重新运行安装命令。详细信息：$errorLine"
}

function Get-ManagedProxyArguments {
    param([string] $Uri)
    $arguments = @{}
    if ($env:KK_DAEMON_INSTALL_PROXY_ENV -ne "1") { return $arguments }

    $target = [Uri] $Uri
    $direct = [string]::IsNullOrEmpty($env:HTTPS_PROXY)
    if (-not $direct -and -not [string]::IsNullOrEmpty($env:NO_PROXY)) {
        foreach ($item in $env:NO_PROXY.Split(",")) {
            $rule = $item.Trim()
            # Release URLs use DNS names; numeric address and CIDR rules cannot match them.
            if ($rule -notmatch '^(\*|(?:\*\.)?\.?[a-zA-Z0-9.-]+)(?::([0-9]+))?$') { continue }
            $hostRule = $Matches[1]
            if ($Matches[2] -and [int] $Matches[2] -ne $target.Port) { continue }
            if ($hostRule -eq "*") { $direct = $true; break }
            $hostRule = $hostRule -replace '^\*\.', '' -replace '^\.', ''
            if ($target.Host -ieq $hostRule -or $target.Host.EndsWith(".$hostRule", [StringComparison]::OrdinalIgnoreCase)) {
                $direct = $true
                break
            }
        }
    }
    # PowerShell 5.1 has no -NoProxy; suppress the machine default explicitly.
    [Net.WebRequest]::DefaultWebProxy = $null
    if ($direct) {
        if ($PSVersionTable.PSVersion.Major -ge 6) { $arguments.NoProxy = $true }
    }
    else {
        $arguments.Proxy = $env:HTTPS_PROXY
    }
    return $arguments
}

function Get-ReleaseArchive {
    # PS 5.1 otherwise negotiates obsolete TLS on some Windows installations.
    $savedProtocol = [Net.ServicePointManager]::SecurityProtocol
    $savedProxy = [Net.WebRequest]::DefaultWebProxy
    try {
        [Net.ServicePointManager]::SecurityProtocol =
            $savedProtocol -bor [Net.SecurityProtocolType]::Tls12
        # The generated command always pins the official release; no mutable latest is resolved.
        $script:PhaseCode = "version"
        Assert-Version -Value $Version
        $tag = "v$($script:TargetVersion)"
        $script:ResolvedReleaseTag = $tag
        # The release matrix publishes windows for amd64 only; the fixed asset name is the
        # Windows daemon distribution for this host.
        $asset = "kk-cli-$tag-windows-amd64.tar.gz"
        $baseUri = "https://github.com/fengwk/kk-studio/releases/download/$tag"
        $proxyArguments = Get-ManagedProxyArguments -Uri $baseUri
        $script:PhaseCode = "download"
        $script:DownloadDirectory = Join-Path ([IO.Path]::GetTempPath()) (
            "kk-studio-release-" + [Guid]::NewGuid().ToString("N")
        )
        New-PrivateDirectory -Path $script:DownloadDirectory
        $script:DownloadedArchive = Join-Path $script:DownloadDirectory $asset
        $script:StagedLib = Join-Path $script:DownloadDirectory "lib"
        $checksumPath = "$($script:DownloadedArchive).sha256"
        try {
            Invoke-WebRequest -UseBasicParsing -Uri "$baseUri/$asset" `
                -OutFile $script:DownloadedArchive @proxyArguments | Out-Null
            Invoke-WebRequest -UseBasicParsing -Uri "$baseUri/$asset.sha256" `
                -OutFile $checksumPath @proxyArguments | Out-Null
        }
        catch {
            if ($_.Exception -is [System.InvalidOperationException]) { throw }
            Throw-Failure "无法下载：正式版本获取失败。请检查网络后重试。"
        }
        $script:PhaseCode = "verify"
        $checksum = [IO.File]::ReadAllText($checksumPath)
        $pattern = "\A([0-9a-f]{64})  " + [regex]::Escape($asset) + "\n\z"
        if ($checksum -cnotmatch $pattern) {
            Throw-Failure "校验失败：SHA256 文件格式无效。"
        }
        $expectedHash = $Matches[1]
        $actualHash = (Get-FileHash -LiteralPath $script:DownloadedArchive -Algorithm SHA256).Hash
        if ($actualHash -ne $expectedHash) {
            Throw-Failure "校验失败：SHA256 与正式版本不一致。"
        }
    }
    finally {
        [Net.ServicePointManager]::SecurityProtocol = $savedProtocol
        [Net.WebRequest]::DefaultWebProxy = $savedProxy
    }
}

function Assert-DownloadedArchive {
    if (-not (Test-Path -LiteralPath $script:DownloadedArchive -PathType Leaf) -or
        (Get-Item -LiteralPath $script:DownloadedArchive).Length -le 0) {
        Throw-Failure "downloaded daemon archive not found or empty: $($script:DownloadedArchive)"
    }
    # Windows 10/11 ship tar.exe; it unpacks the release archive without extra tools.
    $tar = Get-Command "tar.exe" -CommandType Application -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($null -eq $tar) {
        Throw-Failure "tar.exe is required to unpack the daemon release archive"
    }
    New-PrivateDirectory -Path $script:StagedLib
    # Windows bsdtar receives narrow argv. Keep the archive and -C arguments ASCII and let the
    # native working directory carry a Unicode profile path.
    $archiveName = Split-Path -Leaf $script:DownloadedArchive
    $unpack = Invoke-NativeProcess -Executable $tar.Source `
        -Arguments @("-xzf", $archiveName, "-C", "lib") `
        -WorkingDirectory $script:DownloadDirectory
    if ($unpack.ExitCode -ne 0) {
        Throw-Failure "downloaded daemon archive could not be unpacked (exit code $($unpack.ExitCode))"
    }
    $daemon = Join-Path $script:StagedLib "kk-cli.exe"
    if (-not (Test-Path -LiteralPath $daemon -PathType Leaf)) {
        Throw-Failure "downloaded daemon archive is missing kk-cli.exe"
    }
    foreach ($requiredPath in @(
        "runtime\code-server\lib\node.exe",
        "runtime\code-server\out\node\entry.js",
        "ide-extension\extension.cjs",
        "runtime-manifest.json"
    )) {
        if (-not (Test-Path -LiteralPath (Join-Path $script:StagedLib $requiredPath) -PathType Leaf)) {
            Throw-Failure "downloaded daemon archive is missing $requiredPath"
        }
    }
    # The Daemon executable receives the Unicode config path directly through argv.
    $result = Invoke-NativeProcess -Executable $daemon -Arguments @("--version") `
        -WorkingDirectory $script:StagedLib
    if ($result.ExitCode -ne 0) {
        Throw-Failure "downloaded daemon archive failed its --version check (exit code $($result.ExitCode))"
    }
    $output = $result.Stdout
    if ($output.TrimEnd([char[]] @("`r", "`n")) -cne
        ("kk-cli " + $script:TargetVersion)) {
        Throw-Failure "daemon --version does not match resolved release tag"
    }
}

function New-ManagementCopy {
    param([Parameter(Mandatory = $true)][string] $SourceRoot)
    $directory = Join-Path ([IO.Path]::GetTempPath()) (
        "kk-studio-managed-" + [Guid]::NewGuid().ToString("N"))
    New-PrivateDirectory -Path $directory
    try {
        Copy-Item -LiteralPath (Join-Path $SourceRoot "kk-cli.exe") `
            -Destination (Join-Path $directory "kk-cli.exe")
        if (-not (Test-Path -LiteralPath (Join-Path $directory "kk-cli.exe") -PathType Leaf)) {
            Throw-Failure "独立管理副本不完整。"
        }
        $script:ManagementDirectory = $directory
        return $directory
    }
    catch {
        if (Test-Path -LiteralPath $directory) {
            Remove-Item -LiteralPath $directory -Recurse -Force
        }
        throw
    }
}

function Start-InstallLockHelper {
    param([Parameter(Mandatory = $true)][string] $HelperRoot)
    $daemon = Join-Path $HelperRoot "kk-cli.exe"
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $daemon
    $startInfo.Arguments = ConvertTo-WindowsCommandLine -Arguments @(
        "install-lock", "hold", $script:EnvironmentsRoot)
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) {
            Throw-Failure "无法启动安装操作锁 helper。"
        }
        $ready = $process.StandardOutput.ReadLineAsync()
        if (-not $ready.Wait(60000)) {
            Throw-Failure "安装操作锁 helper 没有响应；本次未改动任何受管文件。"
        }
        $line = $ready.Result
        # An immediately failing helper closes stdout without printing; wait briefly so the
        # stable busy/failure exit code can be mapped instead of reporting a protocol error.
        if ($null -eq $line) { [void] $process.WaitForExit(5000) }
        if ($process.HasExited) {
            $code = $process.ExitCode
            if ($code -eq 75) {
                Throw-Failure "本机另一个安装操作正在执行；本次未改动任何受管文件。"
            }
            Throw-Failure "无法取得安装操作锁；本次未改动任何受管文件。"
        }
        if ($line -cne "locked") {
            Throw-Failure "无法取得安装操作锁；本次未改动任何受管文件。"
        }
        $script:HelperProcess = $process
        $script:HelperHeld = $true
    }
    catch {
        if (-not $process.HasExited) {
            try { $process.Kill() } catch { }
        }
        $process.Dispose()
        throw
    }
}

function Stop-InstallLockHelper {
    if ($null -eq $script:HelperProcess) {
        return
    }
    $process = $script:HelperProcess
    $script:HelperProcess = $null
    $script:HelperHeld = $false
    try {
        $process.StandardInput.Close()
        if (-not $process.WaitForExit($script:VerifyTimeoutSeconds * 1000)) {
            # 受管发布已完成；helper 未退出是清理问题，必须报告但不能假装已释放。
            try { $process.Kill() } catch { }
            [void] $process.WaitForExit(5000)
            [Console]::Error.WriteLine("安装操作锁 helper 未能正常退出；锁由进程退出释放。")
            $script:LockReleaseFailed = $true
        }
        elseif ($process.ExitCode -ne 0) {
            [Console]::Error.WriteLine("安装操作锁 helper 未能正常释放锁。")
            $script:LockReleaseFailed = $true
        }
    }
    finally {
        $process.Dispose()
    }
}

function Invoke-LockWait {
    param([Parameter(Mandatory = $true)][string] $HelperRoot)
    $daemon = Join-Path $HelperRoot "kk-cli.exe"
    $result = Invoke-NativeProcess -Executable $daemon -Arguments @(
        "install-lock", "wait", $script:EnvironmentRoot, [string] $script:VerifyTimeoutSeconds)
    switch ($result.ExitCode) {
        0 { return }
        76 { Throw-Failure "服务停止后仍持有运行锁，未替换或删除任何受管文件。" }
        default { Throw-Failure "无法确认服务已释放运行锁，未替换或删除任何受管文件。" }
    }
}

function Write-LastOperation {
    param(
        [Parameter(Mandatory = $true)][ValidateSet("succeeded", "failed")][string] $Result,
        [AllowNull()][string] $ErrorCode
    )
    if (-not $script:HelperHeld) { return $false }
    if (-not (Test-Path -LiteralPath $script:EnvironmentRoot -PathType Container)) { return $false }
    $targetVersion = $null
    if (-not [string]::IsNullOrEmpty($script:TargetVersion)) {
        $targetVersion = $script:TargetVersion
    }
    $operationType = if ($Command -eq "recover") { "update" } else { $Command }
    $record = [ordered] @{
        operationId = $script:OperationId
        type = $operationType
        targetVersion = $targetVersion
        phase = $script:PhaseCode
        result = $Result
        time = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        errorCode = $ErrorCode
        rollbackOnline = $script:Upgrade.RollbackOnline
    }
    $json = ($record | ConvertTo-Json -Compress)
    if ($json.Length -gt 4096) {
        [Console]::Error.WriteLine("无法写入本机诊断记录：记录超出上限。")
        return $false
    }
    $temporary = Join-Path $script:EnvironmentRoot (
        ".last-operation.json.tmp." + [Guid]::NewGuid().ToString("N"))
    try {
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::CreateNew)
        $stream.Dispose()
        Set-Acl -LiteralPath $temporary -AclObject (New-PrivateAcl)
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($json + "`n")
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::Open, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try {
            $stream.Write($bytes, 0, $bytes.Length)
            $stream.Flush($true)
        }
        finally {
            $stream.Dispose()
        }
        if (Test-Path -LiteralPath $script:LastOperation) {
            $null = Assert-PrivateFile -Path $script:LastOperation -ExpectedOwnerSid $script:CurrentSid
            [IO.File]::Replace($temporary, $script:LastOperation, [NullString]::Value)
        }
        else {
            [IO.File]::Move($temporary, $script:LastOperation)
        }
        return $true
    }
    catch {
        if (Test-Path -LiteralPath $temporary) {
            Remove-Item -LiteralPath $temporary -Force
        }
        [Console]::Error.WriteLine("无法写入本机诊断记录：$($script:LastOperation)")
        return $false
    }
}

function Remove-ManagedTemporaryDirectory {
    param([AllowNull()][string] $Path)
    if ([string]::IsNullOrEmpty($Path) -or -not (Test-Path -LiteralPath $Path)) { return }
    $root = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
    $full = [IO.Path]::GetFullPath($Path).TrimEnd('\')
    if ($full -eq $root -or -not $full.StartsWith($root + "\", [StringComparison]::OrdinalIgnoreCase)) {
        [Console]::Error.WriteLine("拒绝删除非临时目录：$Path")
        $script:CleanupFailed = $true
        return
    }
    try {
        Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction Stop
    }
    catch {
        [Console]::Error.WriteLine("无法清理临时目录：$full")
        $script:CleanupFailed = $true
    }
}

function Stage-WorkProgram {
    if (Test-Path -LiteralPath $script:WorkDirectory) {
        Assert-PrivateDirectory -Path $script:WorkDirectory
        foreach ($item in @(Get-ChildItem -LiteralPath $script:WorkDirectory -Force)) {
            if ($item.Name -eq "managed-live") { continue }
            Remove-Item -LiteralPath $item.FullName -Recurse -Force
        }
    }
    New-PrivateDirectory -Path $script:WorkDirectory
    $archive = Join-Path $script:WorkDirectory "archive.tar.gz"
    [IO.File]::Copy($script:DownloadedArchive, $archive, $true)
    $lib = Join-Path $script:WorkDirectory "lib"
    New-PrivateDirectory -Path $lib
    $tar = Get-Command "tar.exe" -CommandType Application -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($null -eq $tar) {
        Throw-Failure "tar.exe is required to unpack the daemon release archive"
    }
    # Windows bsdtar receives narrow argv. Never pass the Unicode/spaced user-profile archive or
    # destination paths here; make the working directory native and use ASCII relative arguments.
    $unpack = Invoke-NativeProcess -Executable $tar.Source `
        -Arguments @("-xzf", "archive.tar.gz", "-C", "lib") -WorkingDirectory $script:WorkDirectory
    if ($unpack.ExitCode -ne 0) {
        Throw-Failure "无法在卡片暂存区解包发行归档（exit code $($unpack.ExitCode)）。"
    }
    if (-not (Test-Path -LiteralPath (Join-Path $lib "kk-cli.exe") -PathType Leaf)) {
        Throw-Failure "暂存程序不完整。"
    }
    Assert-BoundedManagedProgram -Path $lib
    return $lib
}

function Write-UpgradeJournal {
    param([Parameter(Mandatory = $true)][ValidateSet("prepared", "old-moved", "published", "committed")][string] $State)
    $journal = Join-Path $script:Upgrade.Directory "transaction.json"
    $temporary = Join-Path $script:Upgrade.Directory (".transaction." + [Guid]::NewGuid().ToString("N"))
    $record = [ordered]@{
        operationId = $script:OperationId
        version = $script:TargetVersion
        oldVersion = $script:Upgrade.OldVersion
        state = $State
        stateDirectory = $script:Upgrade.StateDirectory
        stateFiles = @($script:Upgrade.StateFiles)
        initialStateFiles = @($script:Upgrade.InitialStateFiles)
        started = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    }
    $json = $record | ConvertTo-Json -Compress
    if ($json.Length -gt 4096) { Throw-Failure "受管更新事务记录超出上限。" }
    try {
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::CreateNew)
        $stream.Dispose()
        Set-Acl -LiteralPath $temporary -AclObject (New-PrivateAcl)
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($json + "`n")
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::Open, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try {
            $stream.Write($bytes, 0, $bytes.Length)
            $stream.Flush($true)
        }
        finally {
            $stream.Dispose()
        }
        if (Test-Path -LiteralPath $journal) {
            $null = Assert-PrivateFile -Path $journal -ExpectedOwnerSid $script:CurrentSid
            [IO.File]::Replace($temporary, $journal, [NullString]::Value)
        }
        else {
            [IO.File]::Move($temporary, $journal)
        }
    }
    finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
}

function Get-ManagedCodeStatePaths {
    $metadataPath = Join-Path $script:EnvironmentRoot "daemon.json"
    $null = Assert-PrivateFile -Path $metadataPath -ExpectedOwnerSid $script:CurrentSid
    $metadata = Get-Content -LiteralPath $metadataPath -Raw -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
    if ($metadata.deploymentId -isnot [string] -or $metadata.environmentId -isnot [string] -or
        "$($metadata.deploymentId).$($metadata.environmentId)" -cne $script:TargetSelector -or
        [string]::IsNullOrEmpty([string]$metadata.studioOrigin) -or
        [string]::IsNullOrEmpty([string]$metadata.studioPublicKey)) {
        Throw-Failure "受管卡片元数据无效；未准备更新事务。"
    }
    $issuer = [string]$metadata.studioOrigin + [char]0 + [string]$metadata.studioPublicKey
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $digest = $sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($issuer))
    }
    finally {
        $sha.Dispose()
    }
    $hex = ([BitConverter]::ToString($digest)).Replace("-", "").ToLowerInvariant()
    return @(
        (Join-Path $script:EnvironmentRoot "daemon.json"),
        (Join-Path $script:EnvironmentRoot "configuration-$hex.json"),
        (Join-Path $script:EnvironmentRoot "runtime-invocations.json")
    )
}

function Get-InstalledVersion {
    $result = Invoke-NativeProcess -Executable $script:InstalledDaemon -Arguments @("--version") `
        -WorkingDirectory $script:InstalledLib
    if ($result.ExitCode -ne 0 -or $result.Stdout.TrimEnd([char[]]@("`r", "`n")) -notmatch '\Akk-cli ([0-9A-Za-z._+-]{1,64})\z') {
        Throw-Failure "无法确定当前受管程序版本；未准备更新事务。"
    }
    return $Matches[1]
}

function Find-RecoveryTask {
    return Get-ScheduledTask -ErrorAction Stop |
        Where-Object { $_.TaskPath -eq "\" -and $_.TaskName -eq $script:RecoveryTaskName } |
        Select-Object -First 1
}

function Get-RecoveryPowerShell {
    # The recovery action always uses Windows PowerShell, even if update was invoked in pwsh.
    return Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
}

function Assert-ManagedRecoveryTask {
    param([Parameter(Mandatory = $true)] $Task)
    if ($Task.TaskName -cne $script:RecoveryTaskName -or
        $Task.Description -cne $script:RecoveryTaskDescription) {
        Throw-Failure "拒绝操作同名但非受管的更新恢复任务。"
    }
    $actions = @($Task.Actions)
    $expectedExecutable = Get-RecoveryPowerShell
    $expectedScript = Join-Path $script:WorkDirectory "managed-recovery.ps1"
    $expectedArguments = ConvertTo-WindowsCommandLine -Arguments @(
        "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $expectedScript,
        "-Command", "recover", "-Env", $script:TargetSelector)
    if ($actions.Count -ne 1 -or
        -not ([string]$actions[0].Execute).Equals($expectedExecutable, [StringComparison]::OrdinalIgnoreCase) -or
        -not ([string]$actions[0].Arguments).Equals($expectedArguments, [StringComparison]::Ordinal) -or
        -not ([string]$actions[0].WorkingDirectory).Equals($script:WorkDirectory, [StringComparison]::OrdinalIgnoreCase)) {
        Throw-Failure "拒绝操作恢复动作或路径不匹配的同名计划任务。"
    }
    $principal = $Task.Principal
    if ($null -eq $principal -or
        (Convert-AccountNameToSid -AccountName ([string]$principal.UserId)) -ne $script:CurrentSid) {
        Throw-Failure "拒绝操作非当前用户拥有的更新恢复任务。"
    }
}

function Register-UpgradeRecoveryTask {
    $task = Find-RecoveryTask
    if ($null -ne $task) { Assert-ManagedRecoveryTask -Task $task }
    if ([string]::IsNullOrEmpty($script:InstallerScriptPath) -or
        -not (Test-Path -LiteralPath $script:InstallerScriptPath -PathType Leaf)) {
        Throw-Failure "无法保存独立的更新恢复程序。"
    }
    $scriptPath = Join-Path $script:WorkDirectory "managed-recovery.ps1"
    if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) {
        Throw-Failure "独立更新恢复程序缺失。"
    }
    $null = Assert-PrivateFile -Path $scriptPath -ExpectedOwnerSid $script:CurrentSid
    $powerShell = Get-RecoveryPowerShell
    $arguments = ConvertTo-WindowsCommandLine -Arguments @(
        "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $scriptPath,
        "-Command", "recover", "-Env", $script:TargetSelector)
    $action = New-ScheduledTaskAction -Execute $powerShell -Argument $arguments `
        -WorkingDirectory $script:WorkDirectory
    $logon = New-ScheduledTaskTrigger -AtLogOn -User $script:CurrentSid
    $watch = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) `
        -RepetitionInterval (New-TimeSpan -Minutes 1) -RepetitionDuration (New-TimeSpan -Days 1)
    $principal = New-ScheduledTaskPrincipal -UserId $script:CurrentSid `
        -LogonType Interactive -RunLevel Limited
    $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) `
        -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -MultipleInstances IgnoreNew `
        -RestartCount 10 -RestartInterval (New-TimeSpan -Minutes 1)
    $definition = New-ScheduledTask -Action $action -Trigger @($logon, $watch) `
        -Principal $principal -Settings $settings -Description $script:RecoveryTaskDescription
    Register-ScheduledTask -TaskName $script:RecoveryTaskName -TaskPath "\" `
        -InputObject $definition -Force | Out-Null
    $task = Find-RecoveryTask
    if ($null -eq $task) { Throw-Failure "无法确认更新恢复计划任务已注册。" }
    Assert-ManagedRecoveryTask -Task $task
}

function Remove-UpgradeRecoveryTask {
    $task = Find-RecoveryTask
    if ($null -eq $task) { return }
    Assert-ManagedRecoveryTask -Task $task
    Unregister-ScheduledTask -TaskName $script:RecoveryTaskName -TaskPath "\" -Confirm:$false
}

function Set-DaemonTaskEnabled {
    param([Parameter(Mandatory = $true)][bool] $Enabled)
    $task = Get-RequiredManagedTask
    if ($Enabled) {
        Enable-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -ErrorAction Stop | Out-Null
    }
    else {
        Disable-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -ErrorAction Stop | Out-Null
    }
}

function Flush-ManagedProgram {
    param([Parameter(Mandatory = $true)][string] $Path)
    $pending = [Collections.Generic.Stack[string]]::new()
    $pending.Push($Path)
    while ($pending.Count -gt 0) {
        $directory = $pending.Pop()
        foreach ($item in @(Get-ChildItem -LiteralPath $directory -Force -ErrorAction Stop)) {
            if ($item.PSIsContainer) {
                $pending.Push($item.FullName)
            }
            else {
                # Windows requires a writable handle to flush file buffers. Preserve the archive's attributes.
                $attributes = $item.Attributes
                $readOnly = ($attributes -band [IO.FileAttributes]::ReadOnly) -ne 0
                if ($readOnly) {
                    [IO.File]::SetAttributes($item.FullName, ($attributes -band (-bnot [IO.FileAttributes]::ReadOnly)))
                }
                try {
                    $stream = [IO.File]::Open($item.FullName, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::Read)
                    try { $stream.Flush($true) } finally { $stream.Dispose() }
                }
                finally {
                    if ($readOnly) { [IO.File]::SetAttributes($item.FullName, $attributes) }
                }
            }
        }
    }
}

function Assert-BoundedManagedProgram {
    param([Parameter(Mandatory = $true)][string] $Path)
    Assert-PrivateDirectory -Path $Path
    [long]$totalBytes = 0
    $entryCount = 0
    $pending = [Collections.Generic.Stack[string]]::new()
    $pending.Push($Path)
    while ($pending.Count -gt 0) {
        $directory = $pending.Pop()
        foreach ($item in @(Get-ChildItem -LiteralPath $directory -Force -ErrorAction Stop)) {
            if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                Throw-Failure "受管程序包含重解析路径；拒绝快照。"
            }
            $entryCount++
            if ($entryCount -gt 100000) { Throw-Failure "受管程序文件数量超出快照上限。" }
            if ($item.PSIsContainer) {
                Assert-PrivateDirectory -Path $item.FullName -ProgramChild
                $pending.Push($item.FullName)
            }
            else {
                $null = Assert-PrivateFile -Path $item.FullName -ExpectedOwnerSid $script:CurrentSid -ProgramChild
                $totalBytes += [long]$item.Length
                if ($totalBytes -gt 1073741824) { Throw-Failure "旧程序超过更新事务的 1 GiB 快照上限。" }
            }
        }
    }
}

function New-ManagedCodeStateSnapshot {
    param([Parameter(Mandatory = $true)][string] $SnapshotDirectory)
    New-PrivateDirectory -Path $SnapshotDirectory
    $files = @()
    foreach ($statePath in (Get-ManagedCodeStatePaths)) {
        if (Test-Path -LiteralPath $statePath -PathType Leaf) {
            $null = Assert-PrivateFile -Path $statePath -ExpectedOwnerSid $script:CurrentSid
            if ((Get-Item -LiteralPath $statePath).Length -gt 16777216) {
                Throw-Failure "受管配置/日志文件超过 16 MiB 快照上限。"
            }
            $name = Split-Path -Leaf $statePath
            Copy-PrivateFile -Source $statePath -Destination (Join-Path $SnapshotDirectory $name)
            $files += $name
        }
    }
    if ($files -notcontains "daemon.json") {
        Throw-Failure "更新事务未保存受管卡片元数据。"
    }
    $files = @($files | Sort-Object -Unique)
    $manifestPath = Join-Path $SnapshotDirectory "snapshot.json"
    $temporary = Join-Path $SnapshotDirectory ".snapshot.json.tmp"
    $json = [ordered]@{ operationId = $script:OperationId; stateFiles = $files } | ConvertTo-Json -Compress
    if ($json.Length -gt 4096) { Throw-Failure "配置快照清单超出上限。" }
    try {
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::CreateNew)
        $stream.Dispose()
        Set-Acl -LiteralPath $temporary -AclObject (New-PrivateAcl)
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($json + "`n")
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::Open, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try {
            $stream.Write($bytes, 0, $bytes.Length)
            $stream.Flush($true)
        }
        finally {
            $stream.Dispose()
        }
        [IO.File]::Move($temporary, $manifestPath)
    }
    finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
    return [pscustomobject]@{ Directory = $SnapshotDirectory; Files = $files }
}

function Refresh-ManagedCodeStateSnapshot {
    $staging = Join-Path $script:Upgrade.Directory "state-refresh"
    $final = Join-Path $script:Upgrade.Directory "final-state"
    if (Test-Path -LiteralPath $staging) {
        Assert-PrivateDirectory -Path $staging
        Remove-Item -LiteralPath $staging -Recurse -Force -ErrorAction Stop
    }
    if (Test-Path -LiteralPath $final) {
        Throw-Failure "受管更新已有最终状态快照；拒绝覆盖。"
    }
    $snapshot = New-ManagedCodeStateSnapshot -SnapshotDirectory $staging
    Move-Item -LiteralPath $staging -Destination $final
    $script:Upgrade.StateDirectory = "final-state"
    $script:Upgrade.StateFiles = @($snapshot.Files)
    Write-UpgradeJournal -State "prepared"
}

function Prepare-UpgradeTransaction {
    param([Parameter(Mandatory = $true)][string] $StagedLib)
    Assert-BoundedManagedProgram -Path $script:InstalledLib
    $script:Upgrade.OldVersion = Get-InstalledVersion
    if ($script:Upgrade.OldVersion -ceq $script:TargetVersion) {
        Throw-Failure "目标版本与当前版本相同；升级未开始。"
    }
    $helperDirectory = Join-Path $script:WorkDirectory "managed-recovery-helper"
    New-PrivateDirectory -Path $helperDirectory
    Copy-PrivateFile -Source (Join-Path $StagedLib "kk-cli.exe") `
        -Destination (Join-Path $helperDirectory "kk-cli.exe")
    $scriptPath = Join-Path $script:WorkDirectory "managed-recovery.ps1"
    Copy-PrivateFile -Source $script:InstallerScriptPath -Destination $scriptPath
    Register-UpgradeRecoveryTask
    if (Test-Path -LiteralPath $script:UpgradePath) {
        Throw-Failure "检测到未完成的受管更新恢复记录；拒绝覆盖或并发恢复。"
    }
    New-PrivateDirectory -Path $script:UpgradePath
    $script:Upgrade.Directory = $script:UpgradePath
    Copy-Item -LiteralPath $script:InstalledLib -Destination (Join-Path $script:Upgrade.Directory "previous-lib") -Recurse
    Set-Acl -LiteralPath (Join-Path $script:Upgrade.Directory "previous-lib") -AclObject (New-PrivateAcl -Directory)
    $previousLib = Join-Path $script:Upgrade.Directory "previous-lib"
    Assert-BoundedManagedProgram -Path $previousLib
    Flush-ManagedProgram -Path $previousLib
    $stateDirectory = Join-Path $script:Upgrade.Directory "previous-state"
    $initialSnapshot = New-ManagedCodeStateSnapshot -SnapshotDirectory $stateDirectory
    $script:Upgrade.StateFiles = @($initialSnapshot.Files)
    $script:Upgrade.InitialStateFiles = @($initialSnapshot.Files)
    $script:Upgrade.StateDirectory = "previous-state"
    $candidateLib = Join-Path $script:Upgrade.Directory "candidate-lib"
    Move-Item -LiteralPath $StagedLib -Destination $candidateLib
    Assert-BoundedManagedProgram -Path $candidateLib
    Flush-ManagedProgram -Path $candidateLib
    Write-UpgradeJournal -State "prepared"
    Set-DaemonTaskEnabled -Enabled:$false
}

function Publish-Program {
    param(
        [Parameter(Mandatory = $true)][string] $StagedLib,
        [switch] $Update
    )
    if ($Update) {
        if ([string]::IsNullOrEmpty($script:Upgrade.Directory) -or
            -not (Test-Path -LiteralPath $script:Upgrade.Directory -PathType Container)) {
            Throw-Failure "受管更新事务未准备。"
        }
        $retired = Join-Path $script:Upgrade.Directory "retired-lib"
    }
    else {
        $retired = Join-Path $script:WorkDirectory "retired-lib"
    }
    $candidate = $StagedLib
    $movedPrevious = $false
    if (Test-Path -LiteralPath $script:InstalledLib) {
        Assert-PrivateDirectory -Path $script:InstalledLib
        Move-Item -LiteralPath $script:InstalledLib -Destination $retired -ErrorAction Stop
        $movedPrevious = $true
    }
    try {
        if ($Update) { Write-UpgradeJournal -State "old-moved" }
        Move-Item -LiteralPath $candidate -Destination $script:InstalledLib -ErrorAction Stop
    }
    catch {
        if (-not $Update -and $movedPrevious -and -not (Test-Path -LiteralPath $script:InstalledLib)) {
            Move-Item -LiteralPath $retired -Destination $script:InstalledLib -ErrorAction Stop
        }
        throw
    }
    Set-Acl -LiteralPath $script:InstalledLib -AclObject (New-PrivateAcl -Directory)
    if ($Update) { Write-UpgradeJournal -State "published" }
    if (Test-Path -LiteralPath $retired) {
        Remove-Item -LiteralPath $retired -Recurse -Force -ErrorAction Stop
    }
    $script:Published = $true
}

function Restore-ManagedCodeState {
    $stateDirectory = Join-Path $script:Upgrade.Directory $script:Upgrade.StateDirectory
    $saved = @($script:Upgrade.StateFiles)
    if ($saved -notcontains "daemon.json") {
        Throw-Failure "更新事务缺少必须的卡片元数据快照。"
    }
    $metadataSnapshot = Join-Path $stateDirectory "daemon.json"
    $null = Assert-PrivateFile -Path $metadataSnapshot -ExpectedOwnerSid $script:CurrentSid
    Publish-PrivateFile -Source $metadataSnapshot -Destination (Join-Path $script:EnvironmentRoot "daemon.json")
    foreach ($statePath in (Get-ManagedCodeStatePaths)) {
        $name = Split-Path -Leaf $statePath
        if ($saved -contains $name) {
            $snapshot = Join-Path $stateDirectory $name
            $null = Assert-PrivateFile -Path $snapshot -ExpectedOwnerSid $script:CurrentSid
            Publish-PrivateFile -Source $snapshot -Destination $statePath
        }
        elseif (Test-Path -LiteralPath $statePath) {
            $null = Assert-PrivateFile -Path $statePath -ExpectedOwnerSid $script:CurrentSid
            Remove-Item -LiteralPath $statePath -Force -ErrorAction Stop
        }
    }
}

function Restore-UpgradeTransaction {
    if ([string]::IsNullOrEmpty($script:Upgrade.Directory) -or
        -not (Test-Path -LiteralPath $script:Upgrade.Directory -PathType Container)) {
        return $false
    }
    $previous = Join-Path $script:Upgrade.Directory "previous-lib"
    if (-not (Test-Path -LiteralPath $previous -PathType Container)) {
        Throw-Failure "更新事务缺少旧程序快照；拒绝删除现有程序。"
    }
    Assert-PrivateDirectory -Path $previous
    Set-DaemonTaskEnabled -Enabled:$false
    Stop-DaemonTaskIfRunning -Task (Find-DaemonTask)
    Wait-TaskNotRunning
    $restoreTemp = Join-Path $script:EnvironmentRoot "restore-lib"
    $invokeLockHelperRoot = $script:ManagementDirectory
    if ([string]::IsNullOrEmpty($invokeLockHelperRoot)) {
        Throw-Failure "无法使用独立 helper 等待 Daemon 运行锁释放。"
    }
    Invoke-LockWait -HelperRoot $invokeLockHelperRoot
    foreach ($path in @($script:InstalledLib, $restoreTemp)) {
        if (Test-Path -LiteralPath $path) {
            Assert-PrivateDirectory -Path $path
            Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
        }
    }
    Copy-Item -LiteralPath $previous -Destination $restoreTemp -Recurse
    Set-Acl -LiteralPath $restoreTemp -AclObject (New-PrivateAcl -Directory)
    Move-Item -LiteralPath $restoreTemp -Destination $script:InstalledLib
    Restore-ManagedCodeState
    $script:Upgrade.RollbackApplied = $true
    $script:Published = $false
    $markerPath = Join-Path $script:WorkDirectory "managed-live"
    if (Test-Path -LiteralPath $markerPath) {
        Remove-Item -LiteralPath $markerPath -Force -ErrorAction Stop
    }
    Set-DaemonTaskEnabled -Enabled:$true
    Start-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -ErrorAction Stop
    $proof = $false
    $deadline = [DateTime]::UtcNow.AddSeconds($script:UpgradeReadyTimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        $marker = Read-ManagedLiveMarker
        $task = Find-DaemonTask
        if ($null -ne $marker -and $marker.Version -ceq $script:Upgrade.OldVersion -and
            $null -ne $task -and [string]$task.State -eq "Running") {
            $proof = $true
            break
        }
        Start-Sleep -Seconds 1
    }
    $script:Upgrade.RollbackOnline = $proof
    $script:PreserveManagedLive = $proof
    return $proof
}

function Complete-UpgradeTransactionDirectory {
    if ([string]::IsNullOrEmpty($script:Upgrade.Directory) -or
        -not (Test-Path -LiteralPath $script:Upgrade.Directory -PathType Container)) {
        return
    }
    Assert-PrivateDirectory -Path $script:Upgrade.Directory
    $completed = Join-Path $script:WorkDirectory "managed-upgrade-completed"
    if (Test-Path -LiteralPath $completed) {
        Throw-Failure "存在未清理的已完成事务目录；拒绝覆盖。"
    }
    Move-Item -LiteralPath $script:Upgrade.Directory -Destination $completed
    $script:Upgrade.Directory = $null
}

function Complete-UpgradeRollback {
    if (-not $script:Upgrade.RollbackApplied) { return }
    Complete-UpgradeTransactionDirectory
    try {
        Remove-UpgradeRecoveryTask
    }
    catch {
        $script:PreserveManagedRecovery = $true
        [Console]::Error.WriteLine("旧程序已恢复；独立恢复任务将在下次登录清理。")
    }
}

function Complete-UpgradeCommit {
    Write-UpgradeJournal -State "committed"
    Set-DaemonTaskEnabled -Enabled:$true
    Complete-UpgradeTransactionDirectory
    try {
        Remove-UpgradeRecoveryTask
    }
    catch {
        $script:PreserveManagedRecovery = $true
        [Console]::Error.WriteLine("更新已验证；独立恢复任务将在下次登录清理。")
    }
}

function Read-UpgradeRecoveryJournal {
    $journal = Join-Path $script:Upgrade.Directory "transaction.json"
    $null = Assert-PrivateFile -Path $journal -ExpectedOwnerSid $script:CurrentSid -MaximumBytes 4096
    $record = Get-Content -LiteralPath $journal -Raw -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
    if ($record.state -notin @("prepared", "old-moved", "published", "committed") -or
        $record.version -cnotmatch $script:VersionPattern -or
        $record.oldVersion -cnotmatch $script:VersionPattern -or
        $record.operationId -cnotmatch $script:UuidPattern -or
        $record.stateDirectory -notin @("previous-state", "final-state")) {
        Throw-Failure "更新恢复记录无效；原子任务与事务文件均予以保留。"
    }
    $script:OperationId = [string]$record.operationId
    $script:TargetVersion = [string]$record.version
    $script:Upgrade.OldVersion = [string]$record.oldVersion
    $script:Upgrade.InitialStateFiles = @($record.initialStateFiles)
    $script:Upgrade.StateDirectory = [string]$record.stateDirectory
    $script:Upgrade.StateFiles = @($record.stateFiles)
    $allowedStateName = '\A(?:daemon\.json|runtime-invocations\.json|configuration-[0-9a-f]{64}\.json)\z'
    if (@(($script:Upgrade.InitialStateFiles + $script:Upgrade.StateFiles) |
        Where-Object { $_ -notmatch $allowedStateName }).Count -ne 0) {
        Throw-Failure "更新恢复记录包含不允许还原的卡片路径。"
    }
    return [string]$record.state
}

function Select-UpgradeRestoreSnapshot {
    $allowedStateName = '\A(?:daemon\.json|runtime-invocations\.json|configuration-[0-9a-f]{64}\.json)\z'
    $finalManifest = Join-Path $script:Upgrade.Directory "final-state\snapshot.json"
    if (Test-Path -LiteralPath $finalManifest -PathType Leaf) {
        try {
            $null = Assert-PrivateFile -Path $finalManifest -ExpectedOwnerSid $script:CurrentSid -MaximumBytes 4096
            $manifest = Get-Content -LiteralPath $finalManifest -Raw -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
            $finalFiles = @($manifest.stateFiles)
            if ($manifest.operationId -ceq $script:OperationId -and
                $finalFiles -contains "daemon.json" -and
                @($finalFiles | Where-Object { $_ -notmatch $allowedStateName }).Count -eq 0) {
                foreach ($name in $finalFiles) {
                    $snapshot = Join-Path (Split-Path -Parent $finalManifest) $name
                    $null = Assert-PrivateFile -Path $snapshot -ExpectedOwnerSid $script:CurrentSid
                }
                $script:Upgrade.StateDirectory = "final-state"
                $script:Upgrade.StateFiles = $finalFiles
            }
            else {
                $script:Upgrade.StateDirectory = "previous-state"
                $script:Upgrade.StateFiles = $script:Upgrade.InitialStateFiles
            }
        }
        catch {
            [Console]::Error.WriteLine("警告：读取最终快照失败，继续使用更新前的快照。")
            $script:Upgrade.StateDirectory = "previous-state"
            $script:Upgrade.StateFiles = $script:Upgrade.InitialStateFiles
        }
    }
    else {
        $script:Upgrade.StateDirectory = "previous-state"
        $script:Upgrade.StateFiles = $script:Upgrade.InitialStateFiles
    }
    if ($script:Upgrade.StateFiles -notcontains "daemon.json") {
        Throw-Failure "更新恢复记录缺少卡片元数据快照。"
    }
}

function Invoke-UpgradeRecovery {
    Assert-OptionSet -ForCommand "recover" -Allowed @("Env")
    Initialize-HostContext
    $script:PreserveManagedRecovery = $true
    $source = Join-Path $script:WorkDirectory "managed-recovery-helper"
    if (-not (Test-Path -LiteralPath (Join-Path $source "kk-cli.exe") -PathType Leaf)) {
        $source = $script:InstalledLib
    }
    if (-not (Test-Path -LiteralPath (Join-Path $source "kk-cli.exe") -PathType Leaf)) {
        Throw-Failure "更新恢复缺少可用的安装锁 helper。"
    }
    $helperRoot = New-ManagementCopy -SourceRoot $source
    Start-InstallLockHelper -HelperRoot $helperRoot
    $script:PhaseCode = "recover"
    $script:Upgrade.Directory = $script:UpgradePath
    if (-not (Test-Path -LiteralPath $script:Upgrade.Directory -PathType Container)) {
        Set-DaemonTaskEnabled -Enabled:$true
        Remove-UpgradeRecoveryTask
        return 0
    }
    Assert-PrivateDirectory -Path $script:Upgrade.Directory
    $journal = Join-Path $script:Upgrade.Directory "transaction.json"
    if (-not (Test-Path -LiteralPath $journal -PathType Leaf)) {
        Set-DaemonTaskEnabled -Enabled:$true
        Complete-UpgradeTransactionDirectory
        Remove-UpgradeRecoveryTask
        return 0
    }
    $journalState = Read-UpgradeRecoveryJournal
    Select-UpgradeRestoreSnapshot
    $recoveryTask = Find-RecoveryTask
    if ($null -ne $recoveryTask) { Assert-ManagedRecoveryTask -Task $recoveryTask }
    if ($journalState -eq "committed") {
        Set-DaemonTaskEnabled -Enabled:$true
        if (-not (Write-LastOperation -Result "succeeded" -ErrorCode $null)) {
            Throw-Failure "已验证的新程序仍在运行，但无法持久发布完成记录；事务保留以供重试。"
        }
        Complete-UpgradeTransactionDirectory
        Remove-UpgradeRecoveryTask
        return 0
    }
    [void](Restore-UpgradeTransaction)
    $script:PhaseCode = "rollback"
    if (-not (Write-LastOperation -Result "failed" -ErrorCode "rolled_back")) {
        Throw-Failure "旧程序已恢复，但无法发布有界终止失败记录；事务保留以供重试。"
    }
    Complete-UpgradeRollback
    return 0
}

function Stop-DaemonTaskAndWait {
    param([Parameter(Mandatory = $true)][string] $HelperRoot)
    Stop-DaemonTaskIfRunning -Task (Find-DaemonTask)
    $script:PhaseCode = "wait-lock"
    Invoke-LockWait -HelperRoot $HelperRoot
}

function Remove-CardDataItem {
    param([Parameter(Mandatory = $true)][IO.FileSystemInfo] $Item)
    if ($Item.PSIsContainer) {
        # A directory junction is removed without ever enumerating its target, including in PS 5.1.
        if (($Item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            [IO.Directory]::Delete($Item.FullName, $false)
            return
        }
        foreach ($child in @(Get-ChildItem -LiteralPath $Item.FullName -Force -ErrorAction Stop)) {
            Remove-CardDataItem -Item $child
        }
    }
    Remove-Item -LiteralPath $Item.FullName -Force -ErrorAction Stop
}

function Find-SkillsDirectory {
    # 从父目录枚举，目标缺失的链接也能找到。
    return Get-ChildItem -LiteralPath $script:EnvironmentRoot -Force -ErrorAction Stop |
        Where-Object { $_.Name -eq "skills" }
}

function Remove-Skills {
    Assert-PrivateDirectory -Path $script:EnvironmentRoot
    $skills = Find-SkillsDirectory
    if ($null -ne $skills) { Remove-CardDataItem -Item $skills }
}

function Remove-CardData {
    # 操作锁位于外层 environments\install.lock，可安全移除整个卡片目录，不留壳文件。
    foreach ($item in @(Get-ChildItem -LiteralPath $script:EnvironmentRoot -Force -ErrorAction Stop)) {
        Remove-CardDataItem -Item $item
    }
    Remove-Item -LiteralPath $script:EnvironmentRoot -Force -ErrorAction Stop
    $script:CardDeleted = $true
}

function Register-ManagedDaemonTask {
    param([Parameter(Mandatory = $true)] $Definition)
    $existing = Find-DaemonTask
    if ($null -ne $existing) { Assert-ManagedTask -Task $existing }
    Register-ScheduledTask -TaskName $script:TaskName -TaskPath "\" -InputObject $Definition -Force | Out-Null
}

function Invoke-InstallPreflight {
    param([Parameter(Mandatory = $true)][ValidateSet("install", "update")][string] $Operation)
    Assert-Version -Value $Version
    if ($Operation -eq "install") {
        Assert-OptionSet -ForCommand "install" -Allowed $script:InstallParameterNames
    }
    else {
        Assert-OptionSet -ForCommand "update" -Allowed $script:UpdateParameterNames
        if (-not (Test-Path -LiteralPath $script:EnvironmentRoot -PathType Container)) {
            Throw-Failure "未安装：update 只能更新已有的受管安装。"
        }
        if (-not (Test-Path -LiteralPath $script:InstalledLib -PathType Container)) {
            Throw-Failure "未安装：缺少受管程序目录。"
        }
    }

    $existing = Find-DaemonTask
    if ($null -ne $existing) { Assert-ManagedTask -Task $existing }
    Assert-ManagedLayout -HasTask ($null -ne $existing)

    $existingCard = Test-Path -LiteralPath $script:EnvironmentRoot -PathType Container
    Get-ReleaseArchive
    Assert-DownloadedArchive
    if ($Operation -eq "update") {
        Invoke-DaemonCheck -StagedLib $script:StagedLib
    }
    elseif (-not $existingCard) {
        $script:PhaseCode = "bind"
        Invoke-DaemonBind -StagedLib $script:StagedLib
    }
    $helperRoot = New-ManagementCopy -SourceRoot $script:StagedLib
    $definition = New-DaemonScheduledTaskDefinition `
        -DaemonExecutable $script:InstalledDaemon -DaemonArguments (New-DaemonArgumentList) `
        -WorkingDirectory $script:InstalledLib `
        -UserSid $script:CurrentSid -Description $script:TaskDescription

    # Recheck ownership and target safety after all potentially long-running preflight work.
    $existing = Find-DaemonTask
    if ($null -ne $existing) { Assert-ManagedTask -Task $existing }
    Assert-ManagedLayout -HasTask ($null -ne $existing)
    return [pscustomobject]@{
        HelperRoot = $helperRoot
        Definition = $definition
        ExistingCard = $existingCard
    }
}

function Invoke-LockedInstallUpdate {
    param(
        [Parameter(Mandatory = $true)][ValidateSet("install", "update")][string] $Operation,
        [Parameter(Mandatory = $true)] $Plan
    )
    $helperRoot = $Plan.HelperRoot
    Assert-ManagedLayout -HasTask ($null -ne (Find-DaemonTask))
    if (Test-Path -LiteralPath $script:UpgradePath) {
        Throw-Failure "检测到未完成的更新事务；拒绝并发恢复或覆盖暂存。"
    }

    $script:PhaseCode = "stage"
    $stagedLib = Stage-WorkProgram
    # Updates verify before stopping; existing-card installs bind only after the run lock releases.
    $script:PhaseCode = "stop"
    if ($Operation -eq "update") {
        Prepare-UpgradeTransaction -StagedLib $stagedLib
        $stagedLib = Join-Path $script:Upgrade.Directory "candidate-lib"
    }
    Stop-DaemonTaskAndWait -HelperRoot $helperRoot
    if ($Operation -eq "update") {
        Refresh-ManagedCodeStateSnapshot
    }

    if ($Operation -eq "install" -and $Plan.ExistingCard) {
        $script:PhaseCode = "bind"
        try {
            Invoke-DaemonBind -StagedLib $stagedLib
        }
        catch {
            Resume-StoppedDaemonTask
            throw
        }
    }
    $script:PhaseCode = "validate"
    Invoke-DaemonCheck -StagedLib $stagedLib
    if ($Operation -eq "install") {
        [IO.File]::WriteAllBytes((Join-Path $script:WorkDirectory "awaiting-ready"), [byte[]] @())
    }

    $script:PhaseCode = "publish"
    Publish-Program -StagedLib $stagedLib -Update:($Operation -eq "update")
    if ($Operation -eq "update") {
        Set-DaemonTaskEnabled -Enabled:$true
    }
    Register-ManagedDaemonTask -Definition $Plan.Definition
    $script:PhaseCode = "start"
    if ($Operation -eq "update") {
        Start-AndVerifyManagedUpgrade
        Complete-UpgradeCommit
    }
    else {
        Start-AndVerifyDaemonTask -WaitForReady
    }
    $script:PreserveManagedLive = $true
    $script:PhaseCode = "done"
}

function Invoke-InstallCommon {
    param([Parameter(Mandatory = $true)][ValidateSet("install", "update")][string] $Operation)
    Initialize-HostContext
    $plan = Invoke-InstallPreflight -Operation $Operation
    $script:PhaseCode = "lock"
    # The native lock helper only protects its final directory; create and verify the whole managed
    # directory chain before it so existing inherited parents are rejected and first install has
    # private ACLs. .work and service transitions still happen only after the lock is held.
    foreach ($directory in @($script:InstallRoot, $script:EnvironmentsRoot, $script:EnvironmentRoot)) {
        New-PrivateDirectory -Path $directory
    }
    Start-InstallLockHelper -HelperRoot $plan.HelperRoot
    Invoke-LockedInstallUpdate -Operation $Operation -Plan $plan
}

function Invoke-Install {
    Assert-OptionSet -ForCommand "install" -Allowed $script:InstallParameterNames
    Assert-InstallBindingInputs
    Invoke-InstallCommon -Operation "install"
    $script:SuccessOutput = @(
        "安装完成，环境已连接到 Studio。"
    )
    return 0
}

function Invoke-Update {
    Assert-OptionSet -ForCommand "update" -Allowed $script:UpdateParameterNames
    Invoke-InstallCommon -Operation "update"
    $script:SuccessOutput = @(
        "KK Studio 环境更新完成：程序/任务定义已替换；卡片数据未改动。"
        ""
        "请返回 Studio，确认环境状态为 READY。"
    )
    return 0
}

function Invoke-Status {
    Assert-OptionSet -ForCommand "status" -Allowed @("Env")
    Initialize-HostContext
    $task = Find-DaemonTask
    if ($null -eq $task) {
        [Console]::Error.WriteLine(
            "未安装：找不到受管计划任务 $($script:TaskName)"
        )
        return 1
    }
    try {
        Assert-ManagedTask -Task $task
    }
    catch {
        [Console]::Error.WriteLine($_.Exception.Message)
        return 1
    }

    $info = Get-ScheduledTaskInfo -TaskName $script:TaskName -TaskPath "\"
    $task | Select-Object TaskName, State, Description | Format-List | Out-Host
    $info | Select-Object LastRunTime, LastTaskResult, NextRunTime |
        Format-List | Out-Host
    if (Test-Path -LiteralPath $script:LastOperation -PathType Leaf) {
        $null = Assert-PrivateFile -Path $script:LastOperation -ExpectedOwnerSid $script:CurrentSid -MaximumBytes 4096
        Get-Content -LiteralPath $script:LastOperation | Out-Host
    }
    Write-Host (
        "Task Scheduler does not capture daemon stdout/stderr; " +
        "task state is not gateway health."
    )
    if ([string] $task.State -eq "Running") {
        return 0
    }
    [Console]::Error.WriteLine(
        "$($script:TaskName) is installed but not Running"
    )
    return 3
}

function Invoke-Uninstall {
    Assert-OptionSet -ForCommand "uninstall" -Allowed @("Env", "DeleteCardData")
    Initialize-HostContext
    if (-not (Test-Path -LiteralPath $script:EnvironmentRoot -PathType Container)) {
        Write-Host "KK Studio 环境未安装受管服务。配置、凭据与用户数据均已保留。"
        return 0
    }
    $task = Find-DaemonTask
    $hasLib = Test-Path -LiteralPath $script:InstalledLib -PathType Container
    # 只有配置/数据而没有任务或程序时无事可做；任务已被移除但 lib 仍残留时仍要完成清理。
    if ($null -eq $task -and -not $hasLib) {
        if ($DeleteCardData) {
            Throw-Failure "无法取得卡片操作锁；受管程序不存在，未删除任何卡片数据。" -Action "卸载"
        }
        if ($null -ne (Find-SkillsDirectory)) {
            Throw-Failure "无法取得卡片操作锁；受管程序不存在，未删除技能目录。" -Action "卸载"
        }
        Write-Host "KK Studio 环境未安装受管服务。配置、凭据与用户数据均已保留。"
        return 0
    }
    if ($null -ne $task) {
        Assert-ManagedTask -Task $task
        Assert-ManagedLayout -HasTask $true
    }
    else {
        # lib 残留没有任务可核对，但仍必须是本卡片私有目录布局；绝不删除未知路径。
        Assert-ManagedLayout -HasTask $true
    }
    if (-not $hasLib) {
        Throw-Failure "找不到当前安装程序，无法取得独立管理副本；未删除任何文件。" -Action "卸载"
    }
    # 从当前安装取得独立管理副本后再删除 lib；helper 不加载即将删除的模块。
    $helperRoot = New-ManagementCopy -SourceRoot $script:InstalledLib
    $script:PhaseCode = "lock"
    Start-InstallLockHelper -HelperRoot $helperRoot
    $script:PhaseCode = "stop"
    Stop-DaemonTaskAndWait -HelperRoot $helperRoot
    $script:PhaseCode = "publish"
    # 先于任务和程序删除，失败后仍可取得操作锁重试。
    Remove-Skills
    Unregister-ManagedDaemonTask
    Remove-Item -LiteralPath $script:InstalledLib -Recurse -Force
    $script:PhaseCode = "done"
    if ($DeleteCardData) {
        $script:SuccessOutput = @(
            "KK Studio 环境已卸载，受管服务、程序与卡片目录已彻底移除。"
        )
    }
    else {
        $script:SuccessOutput = @(
            "KK Studio 环境已卸载，受管服务、程序和技能已移除。"
            ""
            "配置、凭据与用户数据已保留。"
        )
    }
    return 0
}

function Remove-WorkDirectory {
    if (-not (Test-Path -LiteralPath $script:WorkDirectory)) { return }
    # Non-update publication keeps the previous program here until candidate publication completes.
    if (-not (Test-Path -LiteralPath $script:InstalledLib) -and
        (Test-Path -LiteralPath (Join-Path $script:WorkDirectory "retired-lib") -PathType Container)) {
        return
    }
    try {
        Assert-PrivateDirectory -Path $script:WorkDirectory
        if ($script:PreserveManagedLive -or $script:PreserveManagedRecovery) {
            foreach ($item in @(Get-ChildItem -LiteralPath $script:WorkDirectory -Force -ErrorAction Stop)) {
                if ($item.Name -eq "managed-live" -and $script:PreserveManagedLive) { continue }
                if (@("managed-recovery.ps1", "managed-recovery-helper") -contains $item.Name -and
                    $script:PreserveManagedRecovery) { continue }
                Remove-Item -LiteralPath $item.FullName -Recurse -Force -ErrorAction Stop
            }
        }
        else {
            Remove-Item -LiteralPath $script:WorkDirectory -Recurse -Force -ErrorAction Stop
        }
    }
    catch {
        # 清理失败必须被看见：成功结果不能建立在未清理的受管暂存之上。
        $script:CleanupFailed = $true
        [Console]::Error.WriteLine("受管暂存未能完全清理：$($script:WorkDirectory)")
    }
}

function Complete-LockedSuccess {
    param([Parameter(Mandatory = $true)][int] $Code)
    # 先清理受管暂存，再写成功结果；任何真实清理或记录错误都不能宣称成功。
    Remove-WorkDirectory
    if (-not $script:CleanupFailed -and $Code -eq 0 -and $Command -eq "uninstall" -and $DeleteCardData) {
        $script:PhaseCode = "cleanup"
        Remove-CardData
    }
    if ($script:CleanupFailed) {
        [void] (Write-LastOperation -Result "failed" -ErrorCode "cleanup")
        [Console]::Error.WriteLine("受管暂存未能完全清理；未自动回滚。")
        return 1
    }
    if ($script:CardDeleted -and $Code -eq 0) {
        if ($null -ne $script:SuccessOutput) {
            foreach ($line in $script:SuccessOutput) { Write-Host $line }
        }
        return $Code
    }
    if (-not (Write-LastOperation -Result "succeeded" -ErrorCode $null)) {
        return 1
    }
    if ($null -ne $script:SuccessOutput) {
        # 清理与固定记录都成功后，才输出成功文案（与 Unix 版同一顺序契约）。
        foreach ($line in $script:SuccessOutput) { Write-Host $line }
    }
    return $Code
}

function Write-LockedFailureDiagnostics {
    param([Parameter(Mandatory = $true)][AllowEmptyString()][string] $Failure)
    if (-not $script:HelperHeld) { return $Failure }
    if ($null -ne $script:Upgrade.Directory -and $Command -ne "recover") {
        try {
            $journalPath = Join-Path $script:Upgrade.Directory "transaction.json"
            if (-not (Test-Path -LiteralPath $journalPath) -and
                -not $script:Published -and -not $script:StopAttempted) {
                Complete-UpgradeTransactionDirectory
                Remove-UpgradeRecoveryTask
            }
            else {
                [void] (Restore-UpgradeTransaction)
            }
        }
        catch {
            $script:Upgrade.RollbackOnline = $false
            $Failure += "`n受管更新回滚未完成；独立恢复任务将保留以供重试。"
        }
    }
    if ($Command -ne "recover") {
        $failureRecordWritten = $false
        if ($null -eq $script:Upgrade.Directory -or
            ($script:Upgrade.RollbackApplied -and $script:Upgrade.RollbackOnline -ne $null)) {
            $failureRecordWritten = Write-LastOperation -Result "failed" -ErrorCode $script:PhaseCode
        }
        if ($script:Upgrade.RollbackApplied -and $script:Upgrade.RollbackOnline -ne $null) {
            if ($failureRecordWritten) {
                Complete-UpgradeRollback
            }
            else {
                $Failure += "`n旧程序已恢复，但终止失败记录未能持久发布；恢复事务保留以供重试。"
            }
        }
    }
    # 保留真实锁状态：finally 仍要清理本次暂存并释放 helper。
    if ($script:Published -and $null -ne $script:Upgrade.Directory) {
        $Failure += "`n更新已开始发布；独立恢复任务已保留并将重试回滚，必要时会在下次登录继续。"
    }
    elseif ($script:TaskResumed) {
        $Failure += "`n已请求重新启动原服务，请在 Studio 确认连接状态。"
    }
    elseif ($script:StopAttempted -and -not $script:Upgrade.RollbackApplied) {
        $Failure += "`n受管程序尚未替换；已尝试停止服务，请检查服务状态。"
        if (-not [string]::IsNullOrEmpty($script:TaskResumeFailure)) {
            $Failure += "`n原服务未能重新启动：$($script:TaskResumeFailure)"
        }
    }
    return $Failure
}

function Invoke-Main {
    $code = 0
    $failure = $null
    try {
        switch ($Command) {
            "install" { $code = Invoke-Install }
            "update" { $code = Invoke-Update }
            "recover" { $code = Invoke-UpgradeRecovery }
            "status" { $code = Invoke-Status }
            "uninstall" { $code = Invoke-Uninstall }
            "help" {
                Assert-OptionSet -ForCommand "help" -Allowed @()
                Write-Usage
                $code = 0
            }
        }
        if ($script:HelperHeld -and $Command -ne "recover") {
            $code = Complete-LockedSuccess -Code $code
        }
    }
    catch {
        $failure = Write-LockedFailureDiagnostics -Failure $_.Exception.Message
    }
    finally {
        # 只有本次真正持有操作锁时才清理 .work；status/help 绝不动卡片文件。
        if ($script:HelperHeld -and -not (Test-Path -LiteralPath $script:UpgradePath)) {
            Remove-WorkDirectory
        }
        Stop-InstallLockHelper
        Remove-ManagedTemporaryDirectory -Path $script:ManagementDirectory
        Remove-ManagedTemporaryDirectory -Path $script:DownloadDirectory
        if ($script:CleanupFailed) {
            [Console]::Error.WriteLine("受管临时文件未能完全清理。")
        }
        if (($script:CleanupFailed -or $script:LockReleaseFailed) -and $null -eq $failure -and $code -eq 0) { $code = 1 }
    }
    if ($null -ne $failure) {
        throw [System.InvalidOperationException]::new($failure)
    }
    return $code
}

if ($MyInvocation.InvocationName -ne ".") {
    try {
        $exitCode = Invoke-Main
        exit $exitCode
    }
    catch {
        [Console]::Error.WriteLine($_.Exception.Message)
        exit 1
    }
}
