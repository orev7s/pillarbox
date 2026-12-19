param([switch]$SkipBuild)

$ErrorActionPreference = "Stop"
# Gradle, the JDK and Android SDK are supplied by the caller, not by this script.
$tasks = @("packageModule")
if (-not $SkipBuild) {
    $tasks += ":app:assembleDebug"
}
& gradle -p $PSScriptRoot @tasks --console=plain
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Module ZIP: $PSScriptRoot/dist"
if (-not $SkipBuild) {
    Write-Host "Local debug APK: $PSScriptRoot/app/build/outputs/apk/debug/app-debug.apk"
}
