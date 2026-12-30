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
$script:WorkDirectory = Join-Path $card '.work'
$script:InstalledLib = Join-Path $card 'lib'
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
$staged = Stage-WorkProgram
Assert-BoundedManagedProgram -Path $staged
Assert-BoundedManagedProgram -Path $script:InstalledLib

$snapshot = Join-Path $script:WorkDirectory 'previous-lib'
Copy-Item -LiteralPath $script:InstalledLib -Destination $snapshot -Recurse
Set-Acl -LiteralPath $snapshot -AclObject (New-PrivateAcl -Directory)
Assert-BoundedManagedProgram -Path $snapshot
$file = Join-Path $snapshot 'nested\program.bin'
$attributes = [IO.File]::GetAttributes($file)
try {
    [IO.File]::SetAttributes($file, ($attributes -bor [IO.FileAttributes]::ReadOnly))
    Flush-ManagedProgram -Path $snapshot
    if (([IO.File]::GetAttributes($file) -band [IO.FileAttributes]::ReadOnly) -eq 0) {
        throw 'Flushing program files must preserve the read-only attribute'
    }
} finally {
    [IO.File]::SetAttributes($file, $attributes)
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
$acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($everyone, 'Read', 'Allow'))
Set-Acl -LiteralPath $file -AclObject $acl
Assert-Rejected { Assert-BoundedManagedProgram -Path $snapshot } 'program file granting access to another SID'
