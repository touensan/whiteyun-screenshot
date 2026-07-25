param(
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$root = Resolve-Path (Join-Path $PSScriptRoot "..")

& (Join-Path $PSScriptRoot "c73_feedback_smoke_check.ps1") -SkipBuild

$capture = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/CaptureService.java")
$main = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/MainActivity.java")
$preferences = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/AppPreferences.java")
$preview = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/PreviewActivity.java")
$diagnostics = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/Diagnostics.java")
$selfTest = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/debug/java/com/whiteyun/screenshot/StitchSelfTestActivity.java")

foreach ($needle in @(
    "EXTRA_REVERSE_SCROLL",
    "autoScrollReverseDirection = reverseScrollRequested",
    "Collections.reverse(files)",
    "&& !(MODE_AUTO.equals(captureMode) && autoScrollReverseDirection)",
    "usesColorManagedCaptureReader",
    "Build.VERSION_CODES.UPSIDE_DOWN_CAKE"
)) {
    if (-not $capture.Contains($needle)) {
        throw "Missing reverse/API 33 capture fix: $needle"
    }
}

foreach ($needle in @(
    "reverseScrollOption",
    "AppPreferences.isReverseAutoScrollEnabled",
    "CaptureService.EXTRA_REVERSE_SCROLL"
)) {
    if (-not $main.Contains($needle)) {
        throw "Missing reverse-scroll UI wiring: $needle"
    }
}
if (-not $preferences.Contains("capture_reverse_auto_scroll")) {
    throw "Reverse-scroll preference is not persisted"
}

foreach ($needle in @(
    "shouldUseWholeImageFallback",
    "PREVIEW_FALLBACK_MIN_DECODED_WIDTH",
    "MediaStore.MediaColumns.WIDTH",
    "MediaStore.MediaColumns.HEIGHT"
)) {
    if (-not $preview.Contains($needle)) {
        throw "Missing ultra-long preview/gallery geometry guard: $needle"
    }
}
foreach ($needle in @(
    "Runtime headroom MB",
    "appendAutoEvidenceSummary",
    "appendStitchGeometrySummary",
    "geometryDrift",
    "finishReason"
)) {
    if (-not $diagnostics.Contains($needle)) {
        throw "Missing cloud diagnostic geometry summary: $needle"
    }
}
foreach ($needle in @(
    "Android 13 must use the OEM-compatible ImageReader constructor",
    "extreme long preview must not stretch a few-pixel-wide fallback"
)) {
    if (-not $selfTest.Contains($needle)) {
        throw "Missing runnable boundary self-check: $needle"
    }
}

$stringFiles = Get-ChildItem -LiteralPath (Join-Path $root "app/src/main/res") `
    -Recurse -Filter "strings.xml"
foreach ($file in $stringFiles) {
    $content = Get-Content -Raw -LiteralPath $file.FullName
    if (-not $content.Contains('name="enable_reverse_scroll"')) {
        throw "Missing reverse-scroll translation: $($file.FullName)"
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

Write-Host "C74 power-user feedback check passed"
