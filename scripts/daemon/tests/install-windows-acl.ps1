param([string] $Installer, [string] $Sandbox, [switch] $RecoveryHostOnly)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# The installer explicitly supports loading its functions without invoking its entry point.
. $Installer

$recoveryHost = Get-RecoveryPowerShell
if ((Split-Path -Leaf $recoveryHost) -ne 'powershell.exe' -or -not (Test-Path -LiteralPath $recoveryHost -PathType Leaf)) {
    throw 'Recovery must resolve to the installed Windows PowerShell executable'
}
if ($RecoveryHostOnly) { return }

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
$script:UpgradePath = Join-Path $card 'upgrade'
$script:TargetSelector = '11111111-2222-4333-8444-555555555555.1'
$script:TargetVersion = 'fixture-new'
$script:OperationId = [Guid]::NewGuid().ToString('D')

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
$archive = Invoke-NativeProcess -Executable $tar -Arguments @('-czf', 'fixture.tar.gz', '-C', 'source', 'kk-cli.exe', 'nested') -WorkingDirectory $Sandbox
if ($archive.ExitCode -ne 0) { throw $archive.Stderr }
$script:DownloadedArchive = Join-Path $Sandbox 'fixture.tar.gz'
Publish-Program -StagedLib (Stage-WorkProgram)
Assert-BoundedManagedProgram -Path $script:InstalledLib

$metadata = Join-Path $source 'daemon.json'
[IO.File]::WriteAllText($metadata, '{"deploymentId":"11111111-2222-4333-8444-555555555555","environmentId":"1","studioOrigin":"https://studio.example","studioPublicKey":"synthetic"}')
Copy-PrivateFile -Source $metadata -Destination (Join-Path $card 'daemon.json')

# Only the scheduler and the synthetic executable's version are stubbed. Snapshot, flush,
# journal transitions and directory publication all use the production functions on NTFS.
function Get-InstalledVersion { return 'fixture-old' }
function Register-UpgradeRecoveryTask { }
function Set-DaemonTaskEnabled([bool] $Enabled) { }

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
