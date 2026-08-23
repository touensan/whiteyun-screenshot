param(
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$root = Resolve-Path (Join-Path $PSScriptRoot "..")

$capture = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/CaptureService.java")
$accessibility = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/AutoScrollAccessibilityService.java")
$selfTest = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/debug/java/com/whiteyun/screenshot/StitchSelfTestActivity.java")

foreach ($needle in @(
    "refreshReadyCaptureOptions",
    "AppPreferences.isAutoScrollEnabled(this)",
    "AppPreferences.isManualCaptureEnabled(this)",
    "AppPreferences.isSpeedModeEnabled(this)",
    "AppPreferences.isReverseAutoScrollEnabled(this)",
    "capture_options_at_start"
)) {
    if (-not $capture.Contains($needle)) {
        throw "Missing start-time capture option refresh: $needle"
    }
}
if ($capture -notmatch 'refreshReadyCaptureOptions\(\);\s*overlayStage = OVERLAY_STAGE_RUNNING') {
    throw "Capture options must refresh before the ready session starts"
}

foreach ($needle in @(
    "RELEASE_HOLD_DURATION_MS = 320",
    "RELEASE_TAIL_PX = 12f",
    "SWIPE_END_FRACTION = 0.50f",
    "buildSwipeStroke",
    "buildReleaseStroke",
    "continueStroke",
    "dispatchReleaseHold",
    "release tail suppresses fling"
)) {
    if (-not $accessibility.Contains($needle)) {
        throw "Missing controlled-drag fling prevention: $needle"
    }
}

foreach ($needle in @(
    "controlled auto scroll must keep the pointer down before release",
    "controlled auto scroll must release through a low-velocity hold tail",
    "production auto scroll must advance 25%-40% of the screen"
)) {
    if (-not $selfTest.Contains($needle)) {
        throw "Missing runnable controlled-scroll self-check: $needle"
    }
}

if (-not $SkipBuild) {
    Push-Location $root
    try {
        & .\gradlew.bat :app:assembleDebug
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle assembleDebug failed"
        }
    } finally {
        Pop-Location
    }
}

Write-Host "C78 user-feedback smoke check passed"
