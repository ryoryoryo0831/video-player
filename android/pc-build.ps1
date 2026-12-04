# PC で Orbit をビルドする（テスト・Lint・APK）。-Device を付けると、その端末に入れる。
#
#   .\pc-build.ps1                       # ビルドだけ
#   .\pc-build.ps1 -Device HA29XDDP      # ビルドしてタブレットに上書きインストール
#   .\pc-build.ps1 -Device emulator-5554 # ビルドしてエミュレーターに入れる（x86_64 版）
#   .\pc-build.ps1 -Quick -Device ...    # テストと Lint を省いて APK だけ作る
#
# - 署名は ..\signing の本物の鍵（GitHub と同じ）なので、スマホ・タブレットの Orbit に上書きできる。
# - 版番号は GitHub のいちばん新しいビルドの番号を借りて「1.0.N-pc」にする。
#   次に GitHub で作る版は N+1 になるので、PC の版を入れた端末にも「新しい版」がふつうに届く。
param(
    [string]$Device = "",
    [switch]$Quick
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$watch = [Diagnostics.Stopwatch]::StartNew()

# ビルドが終わったら、Gradle と Kotlin の常駐プロセスを止めて、このスクリプトの出力を手放させる。
# 常駐プロセスは呼んだ側の出力をつかんだまま残るので、出力をパイプでつなぐと、ビルドが 2 分で終わっても
# コマンドがいつまでも終わらなかった（2026-11-30 に 15 分以上待たせた）。次のビルドの立ち上がりは数十秒遅くなる
function Stop-Daemons {
    & .\gradlew.bat --stop 2>&1 | Out-Null
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match "KotlinCompileDaemon|kotlin-daemon" } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

# 結果を 1 行で（テストの件数・失敗、Lint の結果、かかった時間）
function Write-Summary([int]$Code) {
    $tests = 0; $fails = 0
    Get-ChildItem "app\build\test-results\testReleaseUnitTest\*.xml" -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -gt (Get-Date).AddSeconds(-$watch.Elapsed.TotalSeconds) } |
        ForEach-Object {
            $head = Get-Content $_.FullName -Encoding UTF8 -TotalCount 2 | Out-String
            if ($head -match 'tests="(\d+)".*?failures="(\d+)" errors="(\d+)"') {
                $tests += [int]$Matches[1]; $fails += [int]$Matches[2] + [int]$Matches[3]
            }
        }
    $lint = if ($Quick) { "省略" } else {
        $f = "app\build\reports\lint.txt"
        if (Test-Path $f) { (Get-Content $f -Encoding UTF8 | Select-Object -Last 1) } else { "結果なし" }
    }
    $state = if ($Code -eq 0) { "完了" } else { "失敗" }
    Write-Host ("==== ビルド{0}（{1:N0} 秒）・テスト {2} 件（失敗 {3}）・Lint：{4} ====" -f $state, $watch.Elapsed.TotalSeconds, $tests, $fails, $lint)
}

$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

$signing = Join-Path $PSScriptRoot "..\signing"
$env:KEYSTORE_FILE = (Resolve-Path (Join-Path $signing "release.p12")).Path
$env:KEYSTORE_PASSWORD = (Get-Content (Join-Path $signing "password.txt") -Raw).Trim()

$n = gh run list --repo ryoryoryo0831/video-player --workflow android.yml --limit 1 --json number -q ".[0].number"
if (-not $n) { throw "GitHub のビルド番号を取れませんでした（gh にログインしているか確かめてください）" }
$env:GITHUB_RUN_NUMBER = $n
$env:ORBIT_VERSION_SUFFIX = "-pc"
Write-Host "版：1.0.$n-pc"

[string[]]$tasks = if ($Quick) { @("assembleRelease") } else { @("testReleaseUnitTest", "lintRelease", "assembleRelease") }

# 前のビルドを途中で止めたときなど、Gradle の常駐プロセスがビルドのファイルをつかんだまま残っていると
# 「別のプロセスが使用中です」で失敗する（2026-11-23 に起きて、原因探しで時間がかかった）。
# そのときは Gradle を止めて 1 回だけやり直す
$ErrorActionPreference = "Continue"
& .\gradlew.bat @tasks 2>&1 | Tee-Object -Variable gradleOut
$code = $LASTEXITCODE
if ($code -ne 0 -and (($gradleOut | Out-String) -match "別のプロセスが使用中|プロセスはファイルにアクセスできません|being used by another process|FileSystemException|Cannot access output property|Failed to create MD5 hash")) {
    Write-Host "ファイルを Gradle がつかんだままだったので、Gradle を止めてやり直します"
    & .\gradlew.bat --stop | Out-Null
    Start-Sleep -Seconds 2
    & .\gradlew.bat @tasks
    $code = $LASTEXITCODE
}
Stop-Daemons
Write-Summary $code
$ErrorActionPreference = "Stop"
if ($code -ne 0) { throw "ビルドに失敗しました" }

if ($Device) {
    $adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
    $abi = (& $adb -s $Device shell getprop ro.product.cpu.abi).Trim()
    $apk = switch ($abi) {
        "arm64-v8a"   { "app-arm64-v8a-release.apk" }
        "armeabi-v7a" { "app-armeabi-v7a-release.apk" }
        "x86_64"      { "app-x86_64-release.apk" }
        default       { throw "この CPU（$abi）用の APK はありません" }
    }
    Write-Host "$Device（$abi）に $apk を入れます"
    & $adb -s $Device install -r "app\build\outputs\apk\release\$apk"
    if ($LASTEXITCODE -ne 0) { throw "インストールに失敗しました" }
}
