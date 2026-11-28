$ErrorActionPreference = 'Stop'
$version = '8.9'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$tools = Join-Path $root '.tools'
$dist = Join-Path $tools "gradle-$version"
$zip = Join-Path $tools "gradle-$version-bin.zip"

if (-not (Test-Path (Join-Path $dist 'bin/gradle.bat'))) {
    New-Item -ItemType Directory -Force -Path $tools | Out-Null
    if (-not (Test-Path $zip)) {
        $url = "https://services.gradle.org/distributions/gradle-$version-bin.zip"
        Write-Host "Downloading Gradle $version..."
        Invoke-WebRequest -Uri $url -OutFile $zip
    }
    Write-Host "Extracting Gradle $version..."
    Expand-Archive -Path $zip -DestinationPath $tools -Force
}

Push-Location $root
try {
    & (Join-Path $dist 'bin/gradle.bat') @args
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}
