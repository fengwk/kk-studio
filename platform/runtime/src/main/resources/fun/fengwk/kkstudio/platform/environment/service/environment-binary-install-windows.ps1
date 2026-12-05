& {
Set-PSDebug -Off
$ErrorActionPreference = 'Stop'
$version = @@VERSION@@
$releaseBase = @@RELEASE_BASE@@
$asset = "kk-cli-v$version-windows-amd64.tar.gz"
$stage = Join-Path ([IO.Path]::GetTempPath()) ("kk-cli-binary-" + [Guid]::NewGuid().ToString('N'))
$installTemporary = $null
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
  if ($null -eq $tar) { throw 'tar.exe is required to extract the daemon distribution.' }
  $distribution = Join-Path $stage 'distribution'
  New-Item -ItemType Directory -Path $distribution | Out-Null
  & $tar.Source -xzf $archive -C $distribution
  if ($LASTEXITCODE -ne 0) { throw 'Release archive extraction failed.' }
  $daemon = Join-Path $distribution 'kk-cli.exe'
  foreach ($required in @($daemon, (Join-Path $distribution 'runtime\code-server\out\node\entry.js'), (Join-Path $distribution 'ide-extension\extension.cjs'), (Join-Path $distribution 'runtime-manifest.json'))) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "Release distribution entry missing: $required" }
  }
  $daemonItem = Get-Item -LiteralPath $daemon -Force
  if ($daemonItem.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Release kk-cli is not a regular file.' }
  $versionOutput = & $daemon --version
  $versionExitCode = $LASTEXITCODE
  $reportedVersion = ($versionOutput -join "`n").Trim()
  if ($versionExitCode -ne 0 -or $reportedVersion -cne "kk-cli $version") {
    throw 'Downloaded kk-cli version does not match the selected release.'
  }

  $programsDirectory = Join-Path $env:LOCALAPPDATA 'Programs\kk-cli'
  if (-not (Test-Path -LiteralPath $programsDirectory -PathType Container)) {
    New-Item -ItemType Directory -Path $programsDirectory -Force | Out-Null
  }
  $programsItem = Get-Item -LiteralPath $programsDirectory -Force
  if ($programsItem.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'kk-cli installation directory is a reparse point.' }
  $installDirectory = Join-Path $programsDirectory $version
  if (Test-Path -LiteralPath $installDirectory) { throw 'Refusing to replace an existing kk-cli distribution.' }
  $installTemporary = Join-Path $programsDirectory ('.kk-cli-' + [Guid]::NewGuid().ToString('N') + '.tmp')
  Move-Item -LiteralPath $distribution -Destination $installTemporary
  Move-Item -LiteralPath $installTemporary -Destination $installDirectory
  $installTemporary = $null

  $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
  $entries = @($userPath -split ';' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
  if (-not ($entries | Where-Object { [string]::Equals($_.TrimEnd('\'), $installDirectory.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase) })) {
    [Environment]::SetEnvironmentVariable('Path', (($entries + $installDirectory) -join ';'), 'User')
  }
  if ($env:Path -notmatch ('(?i)(^|;)' + [regex]::Escape($installDirectory.TrimEnd('\')) + '(;|$)')) {
    $env:Path = "$installDirectory;$env:Path"
  }
  Write-Host "kk-cli distribution installed at $installDirectory. No configuration, token, or service was created."
  @@BIND_COMMAND@@
}
catch {
  throw 'kk-cli binary installation failed; no daemon service or credentials were configured.'
}
finally {
  if ($installTemporary -and (Test-Path -LiteralPath $installTemporary)) {
    Remove-Item -LiteralPath $installTemporary -Recurse -Force
  }
  if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
}
}
