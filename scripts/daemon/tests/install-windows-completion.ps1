param([string] $Installer, [string] $Scenario)

# Only load definitions. All operations below are synthetic, including the lock and card.
. $Installer uninstall
$DeleteCardData = $Scenario -eq 'delete-release'
$script:ManagementDirectory = 'management'
$script:DownloadDirectory = 'download'
$script:UpgradePath = Join-Path $PWD 'absent-upgrade'

function Invoke-Uninstall {
    $script:HelperHeld = $true
    $script:SuccessOutput = @('SUCCESS')
    return 0
}
function Remove-WorkDirectory { }
function Remove-CardData {
    $script:CardDeleted = $true
    Write-Host "delete:$script:HelperHeld"
}
function Write-LastOperation($Result, $ErrorCode) {
    Write-Host "record:${Result}:$script:HelperHeld"
    return $true
}
function Stop-InstallLockHelper {
    Write-Host 'release'
    $script:HelperHeld = $false
    if ($Scenario -in @('release', 'delete-release')) {
        $script:LockReleaseFailed = $true
        [Console]::Error.WriteLine('release-failed')
    }
}
function Remove-ManagedTemporaryDirectory($Path) {
    Write-Host $Path
    if ($Scenario -eq $Path) { $script:CleanupFailed = $true }
}

$exitCode = Invoke-Main
exit $exitCode
