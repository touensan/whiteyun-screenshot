param(
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"

$root = Resolve-Path (Join-Path $PSScriptRoot "..")
$manifest = Get-Content -Raw -LiteralPath (Join-Path $root "app/src/main/AndroidManifest.xml")
$tile = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/CaptureTileService.java")
$main = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/MainActivity.java")
$accessibility = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/AutoScrollAccessibilityService.java")
$accessibilityXml = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/res/xml/auto_scroll_accessibility_service.xml")
$stitch = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/StitchImagesActivity.java")
$capture = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/main/java/com/whiteyun/screenshot/CaptureService.java")
$selfTest = Get-Content -Raw -LiteralPath (
    Join-Path $root "app/src/debug/java/com/whiteyun/screenshot/StitchSelfTestActivity.java")

foreach ($needle in @(
    ".CaptureTileService",
    "android.permission.BIND_QUICK_SETTINGS_TILE",
    "android.service.quicksettings.action.QS_TILE"
)) {
    if (-not $manifest.Contains($needle)) {
        throw "Missing quick-settings tile manifest wiring: $needle"
    }
}

foreach ($needle in @(
    "extends TileService",
    "startActivityAndCollapse",
    "CaptureTileService.ACTION_CAPTURE",
    "handleCaptureTileIntent"
)) {
    if (-not ($tile.Contains($needle) -or $main.Contains($needle))) {
        throw "Missing quick-settings capture behavior: $needle"
    }
}

foreach ($needle in @(
    'canPerformGestures="true"',
    'canRetrieveWindowContent="false"',
    'android:tileService="com.whiteyun.screenshot.CaptureTileService"'
)) {
    if (-not $accessibilityXml.Contains($needle)) {
        throw "Missing reduced accessibility configuration: $needle"
    }
}
foreach ($forbidden in @("getRootInActiveWindow", "AccessibilityNodeInfo")) {
    if ($accessibility.Contains($forbidden)) {
        throw "Accessibility service still reads window content: $forbidden"
    }
}

foreach ($needle in @(
    "imageCropTops",
    "openImageCropEditor",
    "InputCropPreview",
    "scaledInputCrop",
    "applyInputCrop",
    "Collections.swap(imageCropTops"
)) {
    if (-not $stitch.Contains($needle)) {
        throw "Missing per-image crop behavior: $needle"
    }
}
if (-not $selfTest.Contains("per-image crop must always leave one decoded row")) {
    throw "Missing per-image crop edge-case self-check"
}

foreach ($needle in @(
    "overlayButton(R.string.overlay_done",
    "builder.addAction(R.drawable.ic_stat_capture, getString(R.string.overlay_done)"
)) {
    if (-not $capture.Contains($needle)) {
        throw "The requested Done control was removed: $needle"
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

Write-Host "C73 feedback smoke check passed"
