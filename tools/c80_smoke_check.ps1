param(
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

function Assert-Contains([string]$path, [string[]]$needles, [string]$label) {
    $source = Get-Content -LiteralPath $path -Raw
    foreach ($needle in $needles) {
        if (-not $source.Contains($needle)) {
            throw "Missing C80 $label behavior: $needle"
        }
    }
}

$java = Join-Path $root 'app\src\main\java\com\whiteyun\screenshot'
Assert-Contains (Join-Path $java 'AutoScrollAccessibilityService.java') @(
    'SWIPE_END_FRACTION = 0.50f',
    'swipeDistanceFraction()',
    'a 28%-screen drag keeps ample visual overlap',
    'RELEASE_HOLD_DURATION_MS = 320'
) 'controlled-scroll'
Assert-Contains (Join-Path $java 'CaptureService.java') @(
    'AUTO_FAST_FRAME_PREPARE_MS = 180',
    'AUTO_FAST_SCROLL_SETTLE_MS = 320'
) 'capture-cadence'
Assert-Contains (Join-Path $java 'StreamingLongScreenshotStitcher.java') @(
    'monotonicSplit(',
    'bottom < top',
    'if (top == bottom)',
    'a global Top-K path is'
) 'monotonic-stitch'
Assert-Contains (Join-Path $root 'app\src\debug\java\com\whiteyun\screenshot\StitchSelfTestActivity.java') @(
    'production auto scroll must advance 25%-40% of the screen',
    'crossed 536-535 frame must collapse to an explicit zero-height segment',
    'crossed 352-351 frame must keep global seam order',
    '957-957 redundant frame must remain a valid skipped segment'
) 'runnable-self-check'
Assert-Contains (Join-Path $java 'MainActivity.java') @(
    'requestAddTileService(',
    'TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED',
    'quick_tile_manual_body'
) 'quick-settings-tile'

$feedback = Join-Path $java 'FeedbackActivity.java'
if (Test-Path -LiteralPath $feedback) {
    Assert-Contains $feedback @(
        'Intent.ACTION_OPEN_DOCUMENT',
        'Intent.EXTRA_ALLOW_MULTIPLE',
        'new InputFilter.LengthFilter(CloudSupportClient.MAX_MESSAGE_CHARS)',
        'CloudSupportClient.uploadFeedback(',
        'new ArrayList<>(attachments)'
    ) 'optional-feedback'
    Assert-Contains (Join-Path $java 'CloudSupportClient.java') @(
        'MAX_MESSAGE_CHARS = 3000',
        'MAX_ATTACHMENTS = 8',
        'MAX_ATTACHMENT_BYTES = 50L * 1024L * 1024L',
        'MAX_TOTAL_ATTACHMENT_BYTES = 100L * 1024L * 1024L',
        'Diagnostics.buildReport(context)',
        '"diagnosticFile"',
        'name=\"attachments\"',
        'setChunkedStreamingMode(64 * 1024)'
    ) 'feedback-upload'
    Assert-Contains (Join-Path $root 'app\src\main\AndroidManifest.xml') @(
        'android:name=".FeedbackActivity"'
    ) 'feedback-manifest'
}

$releaseCheck = Join-Path $PSScriptRoot 'c12_release_check.ps1'
if ((Test-Path -LiteralPath $releaseCheck) -and
        -not (Get-Content -LiteralPath $releaseCheck -Raw).Contains('$smokeStages += 80')) {
    throw 'C80 is missing from the release check'
}

if (-not $SkipBuild) {
    & (Join-Path $root 'gradlew.bat') :app:assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) {
        throw "Debug build failed with exit code $LASTEXITCODE"
    }
}

Write-Host 'C80 feedback, tile, scroll, and monotonic-stitch checks passed.'
