# 一键编译并签名 Release APK（自动通过临时 ASCII 盘符映射规避 Windows 中文路径问题）
$ErrorActionPreference = "Stop"
$projectParent = Split-Path -Parent $PSScriptRoot
$drive = @('W:','Y:','X:','V:') | Where-Object { -not (Test-Path "$_\\") } | Select-Object -First 1
if (-not $drive) { throw "未找到可用的临时盘符" }

cmd /c "subst $drive `"$projectParent`""
try {
    Set-Location "$drive\android_app"
    if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
    $gradle = "C:\Users\root\.gradle\local-gradle-8.9\gradle-8.9\bin\gradle.bat"
    & $gradle assembleRelease --no-daemon --warning-mode=summary
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Set-Location $PSScriptRoot
    cmd /c "subst $drive /D" | Out-Null
}

New-Item -ItemType Directory -Force "$PSScriptRoot\release" | Out-Null
$srcApk = "$PSScriptRoot\app\build\outputs\apk\release\app-release.apk"
$dstApk = "$PSScriptRoot\release\真实好友-v1.2.3-release-signed.apk"
Copy-Item -Path $srcApk -Destination $dstApk -Force
Write-Host "Release APK 已生成: $dstApk" -ForegroundColor Green
