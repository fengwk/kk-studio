& {
Set-PSDebug -Off
$ErrorActionPreference = 'Stop'
$version = @@VERSION@@
$releaseBase = @@RELEASE_BASE@@
$asset = "kk-studio-daemon-v$version-windows-amd64.tar.gz"
$stage = Join-Path ([IO.Path]::GetTempPath()) ("kk-studio-binary-" + [Guid]::NewGuid().ToString('N'))
$targetTemporary = $null
try {
  New-Item -ItemType Directory -Path $stage | Out-Null
  $archive = Join-Path $stage $asset
  $checksumFile = "$archive.sha256"
  Invoke-WebRequest -UseBasicParsing -Uri "$releaseBase/$asset" -OutFile $archive
  Invoke-WebRequest -UseBasicParsing -Uri "$releaseBase/$asset.sha256" -OutFile $checksumFile

  $checksum = [IO.File]::ReadAllText($checksumFile)
  $pattern = "\A([0-9a-fA-F]{64})  " + [regex]::Escape($asset) + "\r?\n?\z"
  if ($checksum -cnotmatch $pattern) { throw 'Release SHA256 file is invalid.' }
  $expected = $Matches[1]
  $actual = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
  if ($actual -ine $expected) { throw 'Release SHA256 verification failed.' }

  $tar = Get-Command 'tar.exe' -CommandType Application -ErrorAction SilentlyContinue |
    Select-Object -First 1
  if ($null -eq $tar) { throw 'tar.exe is required to extract the daemon binary.' }
  $extract = Join-Path $stage 'binary'
  New-Item -ItemType Directory -Path $extract | Out-Null
  & $tar.Source -xzf $archive -C $extract './kk-studio-daemon.exe' 2>$null
  if ($LASTEXITCODE -ne 0) { throw 'Release archive extraction failed.' }
  $daemon = Join-Path $extract 'kk-studio-daemon.exe'
  if (-not (Test-Path -LiteralPath $daemon -PathType Leaf)) { throw 'Release archive has no daemon binary.' }
  $daemonItem = Get-Item -LiteralPath $daemon -Force
  if ($daemonItem.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Release daemon is not a regular file.' }
  $versionOutput = & $daemon --version
  $versionExitCode = $LASTEXITCODE
  $reportedVersion = ($versionOutput -join "`n").Trim()
  if ($versionExitCode -ne 0 -or $reportedVersion -cne "kk-studio-daemon $version") {
    throw 'Downloaded daemon version does not match the selected release.'
  }

  $binDirectory = Join-Path $env:LOCALAPPDATA 'Programs\kk-studio\bin'
  if (-not (Test-Path -LiteralPath $binDirectory -PathType Container)) {
    New-Item -ItemType Directory -Path $binDirectory -Force | Out-Null
  }
  $binItem = Get-Item -LiteralPath $binDirectory -Force
  if ($binItem.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Binary directory is a reparse point.' }
  $target = Join-Path $binDirectory 'kk-studio-daemon.exe'
  if (Test-Path -LiteralPath $target) {
    $existing = Get-Item -LiteralPath $target -Force
    if ($existing.PSIsContainer -or ($existing.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
      throw 'Refusing to replace a non-regular daemon path.'
    }
  }
  $targetTemporary = Join-Path $binDirectory ('.kk-studio-daemon-' + [Guid]::NewGuid().ToString('N') + '.tmp')
  Copy-Item -LiteralPath $daemon -Destination $targetTemporary
  Move-Item -LiteralPath $targetTemporary -Destination $target -Force
  $targetTemporary = $null

  $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
  $entries = @($userPath -split ';' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
  if (-not ($entries | Where-Object { [string]::Equals($_.TrimEnd('\'), $binDirectory.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase) })) {
    [Environment]::SetEnvironmentVariable('Path', (($entries + $binDirectory) -join ';'), 'User')
  }
  if ($env:Path -notmatch ('(?i)(^|;)' + [regex]::Escape($binDirectory.TrimEnd('\')) + '(;|$)')) {
    $env:Path = "$binDirectory;$env:Path"
  }
  Write-Host "Daemon binary installed at $target. No configuration, token, or service was created."
  @@BIND_COMMAND@@
}
catch {
  throw 'Daemon binary installation failed; no daemon service or credentials were configured.'
}
finally {
  if ($targetTemporary -and (Test-Path -LiteralPath $targetTemporary)) {
    Remove-Item -LiteralPath $targetTemporary -Force
  }
  if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
}
}
