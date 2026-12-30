param(
    [string] $Installer,
    [string] $Sandbox,
    [switch] $RecoveryHostOnly,
    [string] $Archive,
    [string] $ExpectedVersion
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# Emit only known source coordinates for the Go sandbox. Preserve the archive smoke's own errors.
trap {
    if ($Archive -or $RecoveryHostOnly) { break }
    foreach ($frame in ($_.ScriptStackTrace -split '\r?\n')) {
        if ($frame -match '[\\/](install(?:-windows-acl)?\.ps1):\D*(\d+)$') {
            [Console]::Error.WriteLine(('{0}:{1}' -f $Matches[1], $Matches[2]))
        }
    }
    exit 1
}
# The installer explicitly supports loading its functions without invoking its entry point.
. $Installer

$recoveryHost = Get-RecoveryPowerShell
if ((Split-Path -Leaf $recoveryHost) -ne 'powershell.exe' -or -not (Test-Path -LiteralPath $recoveryHost -PathType Leaf)) {
    throw 'Recovery must resolve to the installed Windows PowerShell executable'
}
if ($RecoveryHostOnly) {
    if ($PSVersionTable.PSVersion.Major -ne 7) { throw 'Run the recovery probe under PowerShell 7' }
    $recoveryVersion = & $recoveryHost -NoProfile -NonInteractive -Command '$PSVersionTable.PSVersion.ToString(2)'
    if ($LASTEXITCODE -ne 0 -or $recoveryVersion -cne '5.1') {
        throw 'Recovery host must run Windows PowerShell 5.1'
    }
    Write-Output 'Windows PowerShell 5.1 recovery host resolved from PowerShell 7'
    return
}

if (-not $Archive) {
    $probe = Join-Path $PSScriptRoot 'install-windows-completion.ps1'
    foreach ($scenario in 'normal', 'release', 'management', 'delete-release') {
        $result = Invoke-NativeProcess -Executable $recoveryHost -WorkingDirectory $Sandbox -Arguments @(
            '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', $probe, $Installer, $scenario
        )
        $first = if ($scenario -eq 'delete-release') { 'delete:True' } else { 'record:succeeded:True' }
        $expected = "$first,release,management,download"
        $expectedCode = 1
        if ($scenario -eq 'normal') {
            $expected += ',SUCCESS'
            $expectedCode = 0
        }
        if ($result.ExitCode -ne $expectedCode -or ($result.Stdout.Trim() -split '\r?\n' -join ',') -cne $expected) {
            throw "Unexpected completion order or exit status: $scenario"
        }
        if (($expectedCode -eq 0) -ne [string]::IsNullOrWhiteSpace($result.Stderr) -or $result.Stderr.Contains('SUCCESS')) {
            throw "Unexpected completion diagnostics: $scenario"
        }
    }
}

function Assert-Rejected([scriptblock] $Check, [string] $Description) {
    try { & $Check } catch [System.InvalidOperationException] { return }
    throw "Expected rejection: $Description"
}

$script:CurrentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$script:PhaseCode = 'sandbox'
$card = Join-Path $Sandbox 'card'
New-PrivateDirectory -Path $card
$script:EnvironmentRoot = $card
$script:WorkDirectory = Join-Path $card '.work'
$script:InstalledLib = Join-Path $card 'lib'
$script:InstalledDaemon = Join-Path $script:InstalledLib 'kk-cli.exe'
$script:UpgradePath = Join-Path $card 'upgrade'
$script:TargetSelector = '11111111-2222-4333-8444-555555555555.1'
$script:TargetVersion = 'fixture-new'
$script:OperationId = [Guid]::NewGuid().ToString('D')

# The program transaction is real, but must never touch the scheduler.
function Register-UpgradeRecoveryTask { }
function Set-DaemonTaskEnabled([bool] $Enabled) { }

function Write-SandboxMetadata {
    $metadata = Join-Path $Sandbox 'metadata.json'
    [IO.File]::WriteAllText($metadata, '{"deploymentId":"11111111-2222-4333-8444-555555555555","environmentId":"1","studioOrigin":"https://studio.example","studioPublicKey":"synthetic"}')
    Copy-PrivateFile -Source $metadata -Destination (Join-Path $card 'daemon.json')
}

function Assert-PublishedArchive([string] $Phase) {
    Assert-PrivateDirectory -Path $script:InstalledLib
    $null = Assert-PrivateFile -Path $script:InstalledDaemon -ExpectedOwnerSid $script:CurrentSid -ProgramChild
    # Windows execution uses the published file's ACL, not POSIX executable bits.
    if ((Get-InstalledVersion) -cne $ExpectedVersion) { throw "Wrong published version after $Phase" }
}

function Assert-ArchiveUpgrade([string] $State, [string] $OldVersion, [string] $OldProgram) {
    $journal = Join-Path $script:UpgradePath 'transaction.json'
    $null = Assert-PrivateFile -Path $journal -ExpectedOwnerSid $script:CurrentSid
    $record = Get-Content -LiteralPath $journal -Raw | ConvertFrom-Json
    if ($record.state -cne $State -or $record.version -cne $ExpectedVersion -or
        $record.oldVersion -cne $OldVersion -or $record.operationId -cne $script:OperationId) {
        throw "Unexpected archive upgrade journal at $State"
    }
    $snapshot = Join-Path $script:UpgradePath 'previous-lib'
    Assert-BoundedManagedProgram -Path $snapshot
    if ([IO.File]::ReadAllText((Join-Path $snapshot 'kk-cli.exe')) -cne $OldProgram) {
        throw "Previous program snapshot changed at $State"
    }
}

if ($Archive) {
    $script:PhaseCode = 'archive-install'
    Assert-Version -Value $ExpectedVersion
    $script:DownloadedArchive = $Archive
    Publish-Program -StagedLib (Stage-WorkProgram)
    Assert-PublishedArchive 'install'
    Write-Output "Windows installer published staged archive version $ExpectedVersion"

    # Keep only one expanded release tree on disk and do not snapshot the large runtime.
    Remove-Item -LiteralPath $script:InstalledLib -Recurse -Force
    New-PrivateDirectory -Path $script:InstalledLib
    $oldVersion = 'fixture-old'
    $oldProgram = 'synthetic previous program'
    [IO.File]::WriteAllText($script:InstalledDaemon, $oldProgram)
    Write-SandboxMetadata

    $script:PhaseCode = 'archive-upgrade'
    $staged = Stage-WorkProgram
    & {
        # Only report a version for the synthetic old program; never execute it.
        function Get-InstalledVersion { return $oldVersion }
        Prepare-UpgradeTransaction -StagedLib $staged
    }
    Assert-ArchiveUpgrade 'prepared' $oldVersion $oldProgram
    Publish-Program -StagedLib (Join-Path $script:UpgradePath 'candidate-lib') -Update
    Assert-PublishedArchive 'update'
    Assert-ArchiveUpgrade 'published' $oldVersion $oldProgram
    Write-Output "Windows installer upgrade published staged archive version $ExpectedVersion"
    return
}

# Existing Go-created directories have a non-propagating owner grant. Accept that form,
# but not an owner grant with only Modify rights, even though it allows writes.
$goDirectory = Join-Path $card 'go-directory'
New-PrivateDirectory -Path $goDirectory
$acl = New-PrivateAcl -Directory
$ownerOnly = "O:$($script:CurrentSid)D:P(A;;FA;;;$($script:CurrentSid))"
$acl.SetSecurityDescriptorSddlForm($ownerOnly)
Set-Acl -LiteralPath $goDirectory -AclObject $acl
Assert-PrivateDirectory -Path $goDirectory
$acl.SetSecurityDescriptorSddlForm("O:$($script:CurrentSid)D:P(A;;0x1301bf;;;$($script:CurrentSid))")
Set-Acl -LiteralPath $goDirectory -AclObject $acl
try {
    Assert-Rejected { Assert-PrivateDirectory -Path $goDirectory } 'owner Modify is not FullControl'
} finally {
    $acl.SetSecurityDescriptorSddlForm($ownerOnly)
    Set-Acl -LiteralPath $goDirectory -AclObject $acl
}
$source = Join-Path $Sandbox 'source'
New-Item -ItemType Directory -Path (Join-Path $source 'nested') -Force | Out-Null
[IO.File]::WriteAllText((Join-Path $source 'kk-cli.exe'), 'not an executable')
[IO.File]::WriteAllText((Join-Path $source 'nested\program.bin'), 'synthetic program')
[IO.File]::WriteAllBytes((Join-Path $source 'nested\empty'), [byte[]]@())
$tar = (Get-Command 'tar.exe' -CommandType Application | Select-Object -First 1).Source
$tarResult = Invoke-NativeProcess -Executable $tar -Arguments @('-czf', 'fixture.tar.gz', '-C', 'source', 'kk-cli.exe', 'nested') -WorkingDirectory $Sandbox
if ($tarResult.ExitCode -ne 0) { throw $tarResult.Stderr }
$script:DownloadedArchive = Join-Path $Sandbox 'fixture.tar.gz'
Publish-Program -StagedLib (Stage-WorkProgram)
Assert-BoundedManagedProgram -Path $script:InstalledLib

Write-SandboxMetadata

# Only the scheduler and the synthetic executable's version are stubbed. Snapshot, flush,
# journal transitions and directory publication all use the production functions on NTFS.
function Get-InstalledVersion { return 'fixture-old' }

$staged = Stage-WorkProgram
$stagedProgram = Join-Path $staged 'nested\program.bin'
[IO.File]::WriteAllText($stagedProgram, 'updated program')
$attributes = [IO.File]::GetAttributes($stagedProgram)
[IO.File]::SetAttributes($stagedProgram, ($attributes -bor [IO.FileAttributes]::ReadOnly))
Prepare-UpgradeTransaction -StagedLib $staged
$snapshot = Join-Path $script:UpgradePath 'previous-lib'
$file = Join-Path $snapshot 'nested\program.bin'
$journal = Join-Path $script:UpgradePath 'transaction.json'
if ((Get-Content -LiteralPath $journal -Raw | ConvertFrom-Json).state -ne 'prepared' -or
    [IO.File]::ReadAllText($file) -cne 'synthetic program') {
    throw 'Upgrade must prepare the journal and keep the previous program'
}
Publish-Program -StagedLib (Join-Path $script:UpgradePath 'candidate-lib') -Update
$published = Join-Path $script:InstalledLib 'nested\program.bin'
try {
    Assert-BoundedManagedProgram -Path $script:InstalledLib
    if ((Get-Content -LiteralPath $journal -Raw | ConvertFrom-Json).state -ne 'published' -or
        [IO.File]::ReadAllText($published) -cne 'updated program' -or
        (Get-Item -LiteralPath (Join-Path $script:InstalledLib 'nested\empty')).Length -ne 0 -or
        ([IO.File]::GetAttributes($published) -band [IO.FileAttributes]::ReadOnly) -eq 0) {
        throw 'Upgrade must publish the new program, keeping empty and read-only files'
    }
} finally {
    [IO.File]::SetAttributes($published, $attributes)
}
Assert-Rejected { $null = Assert-PrivateFile -Path $file -ExpectedOwnerSid $script:CurrentSid } 'inherited ACL on a private file'
$junction = Join-Path $snapshot 'junction'
New-Item -ItemType Junction -Path $junction -Value $source | Out-Null
try {
    Assert-Rejected { Assert-BoundedManagedProgram -Path $snapshot } 'junction in program tree'
} finally {
    [IO.Directory]::Delete($junction)
}
$acl = Get-Acl -LiteralPath $file
$everyone = [Security.Principal.SecurityIdentifier]::new('S-1-1-0')
$rule = [Security.AccessControl.FileSystemAccessRule]::new($everyone, 'Read', 'Allow')
$acl.AddAccessRule($rule)
Set-Acl -LiteralPath $file -AclObject $acl
try {
    Assert-Rejected { Assert-BoundedManagedProgram -Path $snapshot } 'program file granting access to another SID'
} finally {
    $acl.RemoveAccessRuleSpecific($rule)
    Set-Acl -LiteralPath $file -AclObject $acl
}
