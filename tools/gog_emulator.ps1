<#
.SYNOPSIS
Drives the emulator for tools/gog_collection.py's device step: screenshots, taps, the UI tree, and
pushing a GOG setup into the emulator's games folder.

.EXAMPLE
tools\gog_emulator.ps1 -Shot setup-1
tools\gog_emulator.ps1 -Tap 960,540
tools\gog_emulator.ps1 -Ui
tools\gog_emulator.ps1 -Push alone.in.the.dark.1
tools\gog_emulator.ps1 -Remove alone.in.the.dark.1
#>
param(
    [string]$Device = 'emulator-5580',
    # Saves a screenshot as .downloads\gog-collection\shots\<name>.png and prints its path.
    [string]$Shot,
    # Taps x,y.
    [string]$Tap,
    # Prints the texts, ids and bounds of the window's views (uiautomator).
    [switch]$Ui,
    # Copies a ready archive's extracted setup into the games folder, in a folder of its own.
    [string]$Push,
    # Deletes that folder from the games folder.
    [string]$Remove
)
$ErrorActionPreference = 'Stop'
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$repo = Split-Path -Parent $PSScriptRoot
$home_ = Join-Path $repo '.downloads\gog-collection'
$games = '/sdcard/KairoGOG'
function Adb { & $adb -s $Device @args; if ($LASTEXITCODE -ne 0) { throw "adb $args failed ($LASTEXITCODE)" } }

if ($Tap) {
    $x, $y = $Tap -split ','
    Adb shell input tap $x $y
}
if ($Push) {
    $folder = Join-Path $home_ "work\$Push"
    if (-not (Test-Path $folder)) { throw "No extracted setup for $Push at $folder (gog_collection.py extract $Push)" }
    Adb shell mkdir -p "$games/$Push"
    foreach ($file in Get-ChildItem $folder -File -Recurse) {
        Adb push $file.FullName "$games/$Push/$($file.Name)" | Out-Null
    }
    Adb shell ls -l "$games/$Push"
}
if ($Remove) {
    Adb shell rm -rf "$games/$Remove"
}
if ($Ui) {
    Adb shell uiautomator dump /sdcard/kairo-ui.xml | Out-Null
    $xml = [xml]((Adb shell cat /sdcard/kairo-ui.xml) -join '')
    foreach ($node in $xml.SelectNodes('//node')) {
        if ($node.text -or $node.'content-desc' -or $node.'resource-id') {
            '{0} | {1} | {2} | {3}' -f $node.text, $node.'content-desc', $node.'resource-id', $node.bounds
        }
    }
}
if ($Shot) {
    $shots = Join-Path $home_ 'shots'
    New-Item -ItemType Directory -Force $shots | Out-Null
    Adb shell screencap -p /sdcard/kairo-shot.png
    $target = Join-Path $shots "$Shot.png"
    Adb pull /sdcard/kairo-shot.png $target | Out-Null
    Adb shell rm /sdcard/kairo-shot.png
    $target
}
