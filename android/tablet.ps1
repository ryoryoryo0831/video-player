# タブレット（adb の名前 HA29XDDP）の画面を読む・押す・撮るための道具。PowerShell で . .\tablet.ps1 と読み込んで使う。
#
#   Wake-Screen            画面が消えていたら点ける（読み取りの前に必ず呼ばれる）
#   Get-Texts              画面に出ている文字の一覧
#   Tap-Text "設定"        その文字の項目を押す（見つからなければ $false）
#   Save-Shot "名前" 700   画面を撮って、幅 700 に縮めた png を scratch に置く（パスを返す）
#   Get-Focus              いちばん前の画面（アプリ）
#   Wait-Until { 調べる } { 次の一手 } 30
#                          「調べる」が値を返すまで「次の一手」をくり返す。30 秒を過ぎたら打ち切って $null
#   Scroll-ToText "曲名" 30 その文字が出るまで下へ送る（時間の上限つき）
#
# くり返しの操作は、必ず Wait-Until を通す（回数ではなく時間で区切る）。読み取り 1 回に数秒かかるので、
# 回数で区切ると、14 回 × 数秒で 1 分以上待たせた（2026-11-30）
#
# 決まり（2026-11-23、画面が消えたまま読み取りが 10 分待ち続け、ビルドまで巻き込んだため）：
# - ビルド（pc-build.ps1）と、この道具での操作は、別々のコマンドで行う（つなげない）
# - 読み取り（uiautomator dump）は端末側で 15 秒で打ち切る。画面が動き続けている（再生中など）と読めないことがある
param([string]$Serial = "HA29XDDP")

$script:adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$script:dev = $Serial
$script:scratch = Join-Path $env:TEMP "orbit-tablet"
New-Item -ItemType Directory -Force $script:scratch | Out-Null

function Invoke-Adb { & $script:adb -s $script:dev @args }

function Wake-Screen {
    $w = (Invoke-Adb shell dumpsys power | Select-String "mWakefulness=" | Select-Object -First 1).ToString()
    if ($w -notmatch "Awake") {
        Invoke-Adb shell input keyevent KEYCODE_WAKEUP | Out-Null
        Start-Sleep -Milliseconds 800
    }
}

function Get-Ui {
    Wake-Screen
    Invoke-Adb shell "rm -f /sdcard/orbit_ui.xml; timeout 15 uiautomator dump /sdcard/orbit_ui.xml" | Out-Null
    $local = Join-Path $script:scratch "ui.xml"
    Remove-Item $local -ErrorAction SilentlyContinue
    Invoke-Adb pull /sdcard/orbit_ui.xml $local 2>$null | Out-Null
    if (-not (Test-Path $local)) { Write-Warning "画面を読み取れませんでした（画面が動き続けている・消えている）"; return $null }
    [xml](Get-Content $local -Encoding UTF8)
}

function Get-Center($node) {
    $b = $node.bounds -replace '[\[\]]', ' ' -split '[ ,]+' | Where-Object { $_ }
    @([int](([int]$b[0] + [int]$b[2]) / 2), [int](([int]$b[1] + [int]$b[3]) / 2))
}

function Tap-Text([string]$Text) {
    $x = Get-Ui
    if (-not $x) { return $false }
    $n = $x.SelectNodes("//node[@text='$Text']")[0]
    if (-not $n) { return $false }
    $c = Get-Center $n
    Invoke-Adb shell input tap $c[0] $c[1] | Out-Null
    return $true
}

function Get-Texts {
    $x = Get-Ui
    if (-not $x) { return @() }
    $x.SelectNodes("//node[@text!='']") | ForEach-Object { $_.text }
}

function Get-Focus {
    (Invoke-Adb shell dumpsys window | Select-String "mCurrentFocus" | Select-Object -First 1).ToString().Trim()
}

function Wait-Until([scriptblock]$Check, [scriptblock]$Step = $null, [int]$Seconds = 30) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $tries = 0
    while ($true) {
        $tries++
        $r = & $Check
        if ($r) { return $r }
        # 読み取り 1 回に最大 15 秒かかるので、次の 1 回で上限を大きく超えそうなら、ここでやめる
        if ($sw.Elapsed.TotalSeconds -ge $Seconds - 5) { break }
        if ($Step) { & $Step | Out-Null }
    }
    Write-Warning ("{0:N0} 秒で見つからなかったので打ち切りました（{1} 回調べた）" -f $sw.Elapsed.TotalSeconds, $tries)
    $null
}

function Scroll-ToText([string]$Text, [int]$Seconds = 30) {
    Wait-Until { if ((Get-Texts) -contains $Text) { $true } } { Invoke-Adb shell input swipe 600 1400 600 600 300 } $Seconds
}

function Save-Shot([string]$Name, [int]$Width = 700) {
    Wake-Screen
    $raw = Join-Path $script:scratch "raw.png"
    Invoke-Adb shell screencap -p /sdcard/orbit_shot.png | Out-Null
    Invoke-Adb pull /sdcard/orbit_shot.png $raw 2>$null | Out-Null
    Invoke-Adb shell rm /sdcard/orbit_shot.png | Out-Null
    $out = Join-Path $script:scratch "$Name.png"
    ffmpeg -loglevel error -y -i $raw -vf "scale=${Width}:-1" $out
    $out
}
