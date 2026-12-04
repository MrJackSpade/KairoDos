<#
.SYNOPSIS
The device step of tools/gog_collection.py for one ready game, on the test emulator: clears the last
game, pushes this game's GOG setup into the emulator's games folder, refreshes the library, opens
the setup's entry and presses Play (the app installs it, then starts it), and takes a screenshot
every -Every seconds, -Shots times, into .downloads\gog-collection\shots\<game>-<n>.png. When a
screenshot shows the app asking whether to remove the installer, it answers Keep, then sends -Keys.

The emulator's KairoDos must already have finished its first run with /sdcard/KairoGOG as its DOS
folder (tools\gog_emulator.ps1 drives that).

.EXAMPLE
tools\gog_emulator_game.ps1 -Game alqadim.the.genies.curse
#>
param(
    [Parameter(Mandatory = $true)][string]$Game,
    [string]$Device = 'emulator-5580',
    [int]$Shots = 12,
    [int]$Every = 10,
    [int]$After = 5,
    # Key codes sent once GOG's launcher menu shows, such as KEYCODE_1,KEYCODE_ENTER.
    [string[]]$Keys = @()
)
$ErrorActionPreference = 'Stop'
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$package = 'com.loxifi.kairodos'
$here = $PSScriptRoot
function Adb { $out = & $adb -s $Device @args; if ($LASTEXITCODE -ne 0) { throw "adb $args failed ($LASTEXITCODE): $out" }; $out }
function Emu {
    $out = pwsh -NoProfile -File (Join-Path $here 'gog_emulator.ps1') -Device $Device @args
    if ($LASTEXITCODE -ne 0) { throw "gog_emulator.ps1 $args failed ($LASTEXITCODE): $out" }
    $out
}

# The last game's files: its folder in the games folder, and the app's prepared copy and archive cache.
Adb shell am force-stop $package | Out-Null
Adb shell "rm -rf /sdcard/KairoGOG/*" | Out-Null
Adb shell "run-as $package sh -c 'rm -rf files/saves/* cache/dos-archives/*'" | Out-Null

Emu -Push $Game | Out-Null
Adb shell am start -n "$package/com.mrjackspade.kairodos.MainActivity" | Out-Null
Start-Sleep -Seconds 5
# Library menu › Refresh, then close the menu.
Emu -Tap '105,105'
Start-Sleep -Seconds 2
Emu -Tap '400,482'
Start-Sleep -Seconds 8
Adb shell input keyevent KEYCODE_BACK | Out-Null
Start-Sleep -Seconds 2
Emu -Shot "$Game-library" | Out-Null
# The only entry, then Play.
Emu -Tap '1000,285'
Start-Sleep -Seconds 3
Emu -Shot "$Game-page" | Out-Null
Adb logcat -b crash -c | Out-Null
Emu -Tap '1376,575'

Add-Type -AssemblyName System.Drawing
# The y of the Keep button's center when the shot shows the "Remove the installer?" question, else
# null. The question's panel covers the left edge, which is otherwise black; the button's top and
# bottom borders are the first two rows of its border color in the button's column.
function KeepButton([string]$shot) {
    $bitmap = [System.Drawing.Bitmap]::new($shot)
    try {
        $panel = $bitmap.GetPixel(50, 200)
        if ("$($panel.R),$($panel.G),$($panel.B)" -ne '30,39,51') { return $null }
        $borders = @(foreach ($y in 100..450) {
            $pixel = $bitmap.GetPixel(1420, $y)
            $previous = $bitmap.GetPixel(1420, $y - 1)
            $border = "$($pixel.R),$($pixel.G),$($pixel.B)" -eq '46,58,75'
            if ($border -and "$($previous.R),$($previous.G),$($previous.B)" -ne '46,58,75') { $y }
        })
        if ($borders.Count -lt 2) { throw "The installer question is showing in $shot, but its Keep button was not found" }
        [int](($borders[0] + $borders[1]) / 2)
    } finally { $bitmap.Dispose() }
}

# Whether the shot shows GOG's launcher menu: its box is DOS green (0,170,0), blue (0,0,170) or
# magenta (170,0,170). Counted on an 8-pixel grid: launchers seen had 1314+ green, 3758 blue or
# about 1300 magenta; no game screen seen had more than a few green or magenta, and the bluest
# (Duke Nukem's) had 1435 blue.
function LauncherShowing([string]$shot) {
    $bitmap = [System.Drawing.Bitmap]::new($shot)
    try {
        $green = 0
        $blue = 0
        $magenta = 0
        for ($x = 0; $x -lt $bitmap.Width; $x += 8) {
            for ($y = 0; $y -lt $bitmap.Height; $y += 8) {
                $pixel = $bitmap.GetPixel($x, $y)
                # Each channel: 0 is off (under 16), 1 is DOS's 170 (160 to 180), else 2.
                $r = if ($pixel.R -lt 16) { 0 } elseif ($pixel.R -ge 160 -and $pixel.R -le 180) { 1 } else { 2 }
                $g = if ($pixel.G -lt 16) { 0 } elseif ($pixel.G -ge 160 -and $pixel.G -le 180) { 1 } else { 2 }
                $b = if ($pixel.B -lt 16) { 0 } elseif ($pixel.B -ge 160 -and $pixel.B -le 180) { 1 } else { 2 }
                switch ("$r$g$b") { '010' { $green++ } '001' { $blue++ } '101' { $magenta++ } }
            }
        }
        $green -gt 300 -or $blue -gt 2000 -or $magenta -gt 300
    } finally { $bitmap.Dispose() }
}

# Until the installer question shows (at most -Shots looks, -Every seconds apart), then -After
# screenshots -Every seconds apart. When one shows GOG's launcher menu, -Keys are sent (once) and
# -After screenshots follow from there.
$index = 0
$keep = $null
foreach ($look in 1..$Shots) {
    Start-Sleep -Seconds $Every
    $index++
    $shot = Emu -Shot "$Game-$index" | Select-Object -Last 1
    $shot
    $keep = KeepButton $shot
    if ($keep) { break }
}
if ($keep) {
    Emu -Tap "1504,$keep"
    "kept the installer"
    $typed = $false
    $taken = 0
    while ($taken -lt $After) {
        Start-Sleep -Seconds $Every
        $index++
        $taken++
        $shot = Emu -Shot "$Game-$index" | Select-Object -Last 1
        $shot
        if (-not $typed -and $Keys -and (LauncherShowing $shot)) {
            foreach ($key in ($Keys -split ',' | Where-Object { $_ })) {
                Adb shell input keyevent $key | Out-Null
                Start-Sleep -Seconds 1
            }
            $typed = $true
            $taken = 0
            "answered the launcher menu"
        }
    }
} else {
    "the installer question never showed"
}
# The installed archive is in the game's folder once the install is done.
$installed = @(Adb shell ls "/sdcard/KairoGOG/$Game" | Where-Object { $_ -match '\.zip$' })
"installed: $($installed -join ', ')"
$crash = Adb logcat -b crash -d
if ($crash) { "crash log:"; $crash | Select-Object -Last 30 }
