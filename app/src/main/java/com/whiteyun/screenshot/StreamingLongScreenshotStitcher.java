package com.whiteyun.screenshot;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.util.Log;

import ar.com.hjg.pngj.FilterType;
import ar.com.hjg.pngj.ImageInfo;
import ar.com.hjg.pngj.ImageLineInt;
import ar.com.hjg.pngj.PngWriter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;

final class StreamingLongScreenshotStitcher {
    private static final String TAG = "WhiteYunStreamingStitch";
    private static final int PNG_COMPRESSION_LEVEL = 3;
    private static final int FRAME_PNG_COMPRESSION_LEVEL = 1;
    private static final int EDGE_INDICATOR_MIN_SCRUB_PX = 6;
    private static final int EDGE_INDICATOR_MAX_SCRUB_PX = 36;
    private static final int EDGE_INDICATOR_CONTRAST = 24;
    private static final int CROP_BLOCK_ROWS = 256;
    private static final int PATH_RECENT_LIMIT = 5;
    private static final int PATH_MIN_SUPPORT = 3;
    private static final int PATH_STABILITY_TOLERANCE = 96;
    private static final int SESSION_PATH_STABILITY_TOLERANCE = 48;
    private static final int SESSION_PATH_MIN_SUPPORT = 3;
    private static final int PATH_MAX_SCORE_WITHOUT_FULL_SEARCH = 18;
    private static final int MAX_TRANSIENT_FRAMES = 3;
    private static final int MAX_GOOD_SCORE = -10;

    // Only the first three seams always take the full search. Later seams can use
    // the session trajectory. A missed prediction falls back to the normal queue.
    static final class EarlySeams {
        private static volatile EarlySeams queued;
        private final AtomicBoolean busy = new AtomicBoolean();
        private final AtomicReferenceArray<LongScreenshotStitcher.StitchPlan> plans =
                new AtomicReferenceArray<>(PATH_MIN_SUPPORT);
        private File firstFrame;

        void schedule(List<File> frames, int delta, int frameBytes) {
            int index = frames.size() - 2;
            Runtime runtime = Runtime.getRuntime();
            long available = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
            if (index < 0 || index >= plans.length() || available < 5L * frameBytes
                    || !busy.compareAndSet(false, true)) {
                return;
            }
            File first = frames.get(index);
            File second = frames.get(index + 1);
            Thread analysis = new Thread(() -> {
                Bitmap previous = null;
                Bitmap next = null;
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    previous = decode(first);
                    next = decode(second);
                    plans.set(index, LongScreenshotStitcher.analyze(
                            Arrays.asList(previous, next), true, new int[]{0, delta}));
                } catch (IOException | RuntimeException | OutOfMemoryError skipped) {
                    Log.d(TAG, "Early analysis deferred to queue");
                } finally {
                    if (previous != null) previous.recycle();
                    if (next != null) next.recycle();
                    busy.set(false);
                }
            }, "whiteyun-early-seam");
            analysis.start();
        }

        void publish(File first) {
            firstFrame = first;
            queued = this;
        }

        static LongScreenshotStitcher.StitchPlan lookup(File first, int seam, Rect[] matchRects) {
            EarlySeams session = queued;
            if (session == null || !first.equals(session.firstFrame) || seam > session.plans.length()) {
                return null;
            }
            LongScreenshotStitcher.StitchPlan plan = session.plans.get(seam - 1);
            if (plan == null || !Arrays.equals(plan.matchRects, matchRects)) {
                return null;
            }
            Log.d(TAG, "Reused early seam " + seam);
            return plan;
        }
    }

    private StreamingLongScreenshotStitcher() {
    }

    interface ProgressCallback {
        void onProgress(int completed, int total);
    }

    static Result stitch(
            List<File> frameFiles,
            int[] scrollDeltas,
            File output,
            ProgressCallback analyzeProgress,
            ProgressCallback writeProgress) throws IOException {
        if (frameFiles == null || frameFiles.isEmpty()) {
            throw new IllegalArgumentException(WhiteYunScreenshotApp.text(R.string.error_no_frames));
        }
        FrameBounds bounds = readBounds(frameFiles);
        SegmentPlan segments = analyze(frameFiles, scrollDeltas, bounds, analyzeProgress);
        List<File> usable = withoutTransientFrames(frameFiles, segments.plan);
        if (usable.size() < frameFiles.size()) {
            int[] usableDeltas = new int[usable.size()];
            for (int i = 0; scrollDeltas != null && i < usableDeltas.length; i++) {
                int source = frameFiles.indexOf(usable.get(i));
                // The distance to a removed frame says nothing about the distance to the one before it.
                boolean neighbor = i > 0 && frameFiles.indexOf(usable.get(i - 1)) == source - 1;
                usableDeltas[i] = neighbor && source < scrollDeltas.length ? scrollDeltas[source] : 0;
            }
            frameFiles = usable;
            bounds = readBounds(frameFiles);
            segments = analyze(frameFiles, usableDeltas, bounds, analyzeProgress);
        }
        File part = new File(output.getAbsolutePath() + ".part");
        part.delete();
        try {
            writePng(frameFiles, segments, bounds.width, part, writeProgress);
            verify(part, bounds.width, segments.totalHeight);
            publish(part, output);
        } catch (IOException | RuntimeException | Error exception) {
            part.delete();
            throw exception;
        }
        return new Result(output, segments.plan, bounds.width, segments.totalHeight);
    }

    static void crop(File source, Rect crop, File output) throws IOException {
        if (source == null || !source.isFile()) {
            throw new IOException(WhiteYunScreenshotApp.text(R.string.error_stream_source_missing));
        }
        File part = new File(output.getAbsolutePath() + ".part");
        part.delete();
        BitmapRegionDecoder decoder = null;
        try {
            decoder = BitmapRegionDecoder.newInstance(source.getAbsolutePath(), false);
            if (crop == null
                    || crop.left < 0
                    || crop.top < 0
                    || crop.right > decoder.getWidth()
                    || crop.bottom > decoder.getHeight()
                    || crop.isEmpty()) {
                throw new IllegalArgumentException(WhiteYunScreenshotApp.text(R.string.error_stream_crop_invalid));
            }
            writeCroppedPng(decoder, crop, part);
            verify(part, crop.width(), crop.height());
            publish(part, output);
        } catch (IOException | RuntimeException | Error exception) {
            part.delete();
            throw exception;
        } finally {
            if (decoder != null) {
                decoder.recycle();
            }
        }
    }

    static void writeFramePng(Bitmap bitmap, File output) throws IOException {
        if (bitmap == null || bitmap.isRecycled()) {
            throw new IllegalArgumentException(WhiteYunScreenshotApp.text(R.string.error_stream_frame_invalid));
        }
        File parent = output.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create frame dir");
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        ImageInfo imageInfo = new ImageInfo(width, height, 8, true);
        PngWriter writer = new PngWriter(output, imageInfo, true);
        writer.setCompLevel(FRAME_PNG_COMPRESSION_LEVEL);
        writer.setFilterType(FilterType.FILTER_ADAPTIVE_FAST);
        ImageLineInt line = new ImageLineInt(imageInfo);
        int blockRows = Math.min(CROP_BLOCK_ROWS, height);
        int[] argb = new int[width * blockRows];
        int[] rgba = line.getScanline();
        try {
            for (int top = 0; top < height; top += blockRows) {
                int rows = Math.min(blockRows, height - top);
                bitmap.getPixels(argb, 0, width, 0, top, width, rows);
                for (int row = 0; row < rows; row++) {
                    int source = row * width;
                    for (int x = 0, sample = 0; x < width; x++, source++, sample += 4) {
                        int color = argb[source];
                        rgba[sample] = (color >>> 16) & 0xff;
                        rgba[sample + 1] = (color >>> 8) & 0xff;
                        rgba[sample + 2] = color & 0xff;
                        rgba[sample + 3] = (color >>> 24) & 0xff;
                    }
                    writer.writeRow(line);
                }
            }
            writer.end();
        } catch (RuntimeException | Error exception) {
            writer.close();
            output.delete();
            throw exception;
        }
    }

    /**
     * Leaves out frames taken while the page was not at rest. Android stretches a page that is scrolled past its end;
     * such a frame fits neither neighbor and would repeat the end of the page.
     */
    private static List<File> withoutTransientFrames(
            List<File> frameFiles,
            LongScreenshotStitcher.StitchPlan plan) throws IOException {
        ArrayList<File> usable = new ArrayList<>(frameFiles);
        int count = frameFiles.size();
        int[] staticInsets = null;
        for (int first = 1; first < count; first++) {
            if (!fitsPoorly(plan, first)) {
                continue;
            }
            // The page is back where it was before: everything since then was movement at its end.
            int next = Math.min(count - 1, first + MAX_TRANSIENT_FRAMES);
            while (next > first && !showsSame(frameFiles.get(first - 1), frameFiles.get(next))) {
                next--;
            }
            if (next > first) {
                usable.removeAll(frameFiles.subList(first, next + 1));
                Log.i(TAG, "transient frames " + first + ".." + next + " left out, page unchanged");
                first = next;
                continue;
            }
            // The page end was first seen in motion: the frames around the poor seams fit each other.
            int last = first;
            while (last + 1 < count && last - first < MAX_TRANSIENT_FRAMES && fitsPoorly(plan, last + 1)) {
                last++;
            }
            for (next = last; next > first; next--) {
                if (staticInsets == null) {
                    staticInsets = detectStaticInsets(frameFiles);
                }
                if (fitTogether(frameFiles.get(first - 1), frameFiles.get(next), staticInsets)) {
                    usable.removeAll(frameFiles.subList(first, next));
                    Log.i(TAG, "transient frames " + first + ".." + (next - 1) + " left out");
                    first = next;
                    break;
                }
            }
        }
        return usable;
    }

    private static boolean fitsPoorly(LongScreenshotStitcher.StitchPlan plan, int seam) {
        return plan.scores[seam] > MAX_GOOD_SCORE;
    }

    private static boolean showsSame(File first, File second) throws IOException {
        Bitmap one = decode(first);
        Bitmap two = null;
        try {
            two = decode(second);
            return LongScreenshotStitcher.isNearDuplicate(one, two);
        } finally {
            one.recycle();
            if (two != null) {
                two.recycle();
            }
        }
    }

    private static boolean fitTogether(File first, File second, int[] staticInsets) throws IOException {
        Bitmap previous = decode(first);
        Bitmap next = null;
        try {
            next = decode(second);
            LongScreenshotStitcher.PreparedFrames prepared = LongScreenshotStitcher.prepareFrames(
                    Arrays.asList(previous, next), staticInsets[0], staticInsets[1]);
            prepared.minNewContent = 0;
            LongScreenshotStitcher.StitchPlan pair =
                    LongScreenshotStitcher.buildPlan(prepared, true, true, new int[2]);
            return !pair.manualRequired[1] && !fitsPoorly(pair, 1);
        } finally {
            previous.recycle();
            if (next != null) {
                next.recycle();
            }
        }
    }

    private static SegmentPlan analyze(
            List<File> frameFiles,
            int[] scrollDeltas,
            FrameBounds bounds,
            ProgressCallback progress) throws IOException {
        int count = frameFiles.size();
        int[] sourceTops = new int[count];
        int[] sourceBottoms = bounds.heights.clone();
        int[] overlaps = new int[count];
        boolean[] manualRequired = new boolean[count];
        int[] scores = new int[count];
        int[] maxOverlaps = new int[count];
        Rect[] contentRects = new Rect[count];
        int[] seamScores = new int[count];
        int[] consensusScores = new int[count];
        boolean[] noMovement = new boolean[count];
        String[] seamMessages = new String[count];
        int[] usedScrollDeltas = new int[count];
        int[] expectedOverlaps = new int[count];
        Rect[] matchRects = new Rect[count];
        Arrays.fill(expectedOverlaps, -1);
        seamMessages[0] = "";

        if (count == 1) {
            contentRects[0] = new Rect(0, 0, bounds.width, bounds.heights[0]);
            matchRects[0] = new Rect(contentRects[0]);
            LongScreenshotStitcher.StitchPlan plan = new LongScreenshotStitcher.StitchPlan(
                    overlaps, manualRequired, scores, maxOverlaps, contentRects,
                    seamScores, consensusScores, noMovement, seamMessages,
                    usedScrollDeltas, expectedOverlaps, matchRects);
            return new SegmentPlan(sourceTops, sourceBottoms, bounds.heights[0], plan);
        }

        int[] staticInsets = detectStaticInsets(frameFiles);

        LongScreenshotStitcher.FrameFeatures previousFeatures = null;
        Bitmap previous = decode(frameFiles.get(0));
        try {
            for (int i = 1; i < count; i++) {
                Bitmap next = decode(frameFiles.get(i));
                try {
                    ArrayList<Bitmap> pair = new ArrayList<>(2);
                    pair.add(previous);
                    pair.add(next);
                    LongScreenshotStitcher.PreparedFrames prepared = LongScreenshotStitcher.prepareFrames(
                            pair, staticInsets[0], staticInsets[1]);
                    if (previousFeatures != null && previousFeatures.width == prepared.width) {
                        prepared.features[0] = previousFeatures;
                    }
                    // The page usually ends before the last swipe does, so that seam does not follow the
                    // others. In reverse mode it is the first one.
                    boolean lastSeam = i == count - 1;
                    if (lastSeam || i == 1) {
                        prepared.minNewContent = 0;
                    }
                    int delta = scrollDeltas != null && i < scrollDeltas.length
                            ? Math.max(0, scrollDeltas[i])
                            : 0;
                    int expectedOverlap = recentExpectedOverlap(
                            overlaps, manualRequired, noMovement, i);
                    LongScreenshotStitcher.StitchPlan pathPlan = null;
                    boolean pathSupported = false;
                    if (expectedOverlap > 0
                            && hasStableSessionTrajectory(
                                    overlaps, manualRequired, noMovement, i, expectedOverlap)) {
                        pathPlan = LongScreenshotStitcher.analyzePairWithPathExpectedOverlap(
                                prepared, expectedOverlap);
                        pathSupported = !pathPlan.manualRequired[1]
                                && LongScreenshotStitcher.supportsSessionTrajectoryExpectedOverlap(
                                        expectedOverlap,
                                        pathPlan.overlaps[1],
                                        pathPlan.scores[1],
                                        pathPlan.consensusScores[1],
                                        pathPlan.seamScores[1]);
                        Log.i(TAG, "path-first seam=" + i
                                + " expected=" + expectedOverlap
                                + " overlap=" + pathPlan.overlaps[1]
                                + " score=" + pathPlan.scores[1]
                                + " consensus=" + pathPlan.consensusScores[1]
                                + " seamScore=" + pathPlan.seamScores[1]
                                + " accepted=" + pathSupported
                                + " reason=" + pathPlan.seamMessages[1]);
                    }
                    LongScreenshotStitcher.StitchPlan pairPlan = pathSupported ? pathPlan
                            : lastSeam ? null : EarlySeams.lookup(frameFiles.get(0), i, prepared.matchRects);
                    if (pairPlan == null) {
                        pairPlan = LongScreenshotStitcher.buildPlan(prepared, true, true, new int[] {0, delta});
                    }
                    if (pathSupported && (lastSeam
                            || pathPlan.scores[1] > PATH_MAX_SCORE_WITHOUT_FULL_SEARCH)) {
                        // The path only looks 48 px around the usual overlap and accepts a mediocre match there.
                        LongScreenshotStitcher.StitchPlan fullPlan =
                                LongScreenshotStitcher.buildPlan(prepared, true, true, new int[] {0, delta});
                        if (!fullPlan.manualRequired[1] && fullPlan.scores[1] < pathPlan.scores[1]) {
                            pairPlan = fullPlan;
                            pathSupported = false;
                        }
                    }
                    if (pairPlan.manualRequired[1]
                            && expectedOverlap > 0
                            && pathPlan == null) {
                        pathPlan = LongScreenshotStitcher.analyzePairWithPathExpectedOverlap(
                                prepared, expectedOverlap);
                        Log.i(TAG, "path-retry seam=" + i
                                + " expected=" + expectedOverlap
                                + " overlap=" + pathPlan.overlaps[1]
                                + " score=" + pathPlan.scores[1]
                                + " consensus=" + pathPlan.consensusScores[1]
                                + " seamScore=" + pathPlan.seamScores[1]
                                + " manual=" + pathPlan.manualRequired[1]
                                + " reason=" + pathPlan.seamMessages[1]);
                        if (!pathPlan.manualRequired[1]
                                && supportsRecentOverlap(
                                        overlaps,
                                        manualRequired,
                                        noMovement,
                                        i,
                                        pathPlan.overlaps[1],
                                        pathPlan.scores[1],
                                        pathPlan.consensusScores[1],
                                        pathPlan.seamScores[1])) {
                            pairPlan = pathPlan;
                            pathSupported = true;
                        }
                    }
                    if (pairPlan.manualRequired[1]) {
                        Log.i(TAG, "rejected seam=" + i
                                + " overlap=" + pairPlan.overlaps[1]
                                + " score=" + pairPlan.scores[1]
                                + " consensus=" + pairPlan.consensusScores[1]
                                + " static=" + staticInsets[0] + "/" + staticInsets[1]
                                + " reason=" + pairPlan.seamMessages[1]);
                        // ponytail: keep the best visual candidate and its manualRequired flag so a
                        // queued task always produces a recoverable draft; a full Top-K path editor is
                        // the upgrade when a user needs to override an irreducibly periodic seam.
                    }
                    if (pathSupported) {
                        Log.i(TAG, "path-confirmed seam=" + i
                                + " overlap=" + pairPlan.overlaps[1]
                                + " score=" + pairPlan.scores[1]
                                + " consensus=" + pairPlan.consensusScores[1]);
                    }
                    int overlap = pairPlan.overlaps[1];
                    Rect previousMatch = pairPlan.matchRects[0];
                    Rect nextMatch = pairPlan.matchRects[1];
                    int requestedSplit = LongScreenshotStitcher.viewportCropTop(
                            pair,
                            overlap,
                            staticInsets[0],
                            staticInsets[1]);
                    int split = monotonicSplit(
                            requestedSplit,
                            overlap,
                            previousMatch,
                            sourceTops[i - 1]);
                    if (split != requestedSplit) {
                        Log.i(TAG, "monotonic seam=" + i
                                + " split=" + requestedSplit + "->" + split);
                    }

                    sourceBottoms[i - 1] = previousMatch.bottom - (overlap - split);
                    sourceTops[i] = nextMatch.top + split;
                    validateSegment(i - 1, sourceTops[i - 1], sourceBottoms[i - 1], bounds.heights[i - 1]);
                    overlaps[i] = overlap;
                    manualRequired[i] = pairPlan.manualRequired[1];
                    scores[i] = pairPlan.scores[1];
                    maxOverlaps[i] = pairPlan.maxOverlaps[1];
                    seamScores[i] = pairPlan.seamScores[1];
                    consensusScores[i] = pairPlan.consensusScores[1];
                    noMovement[i] = pairPlan.noMovement[1];
                    seamMessages[i] = pathSupported
                            ? WhiteYunScreenshotApp.text(R.string.stream_path_confirmed)
                            : pairPlan.manualRequired[1]
                                    ? WhiteYunScreenshotApp.text(
                                            R.string.stream_low_confidence,
                                            pairPlan.seamMessages[1])
                                    : pairPlan.seamMessages[1];
                    usedScrollDeltas[i] = delta;
                    expectedOverlaps[i] = pairPlan.expectedOverlaps[1];
                    if (matchRects[i - 1] == null) {
                        matchRects[i - 1] = new Rect(previousMatch);
                    }
                    matchRects[i] = new Rect(nextMatch);
                    previousFeatures = prepared.features[1];
                } finally {
                    previous.recycle();
                    previous = next;
                }
                if (progress != null) {
                    progress.onProgress(i, count - 1);
                }
            }
        } finally {
            if (!previous.isRecycled()) {
                previous.recycle();
            }
        }

        long totalHeight = 0L;
        for (int i = 0; i < count; i++) {
            validateSegment(i, sourceTops[i], sourceBottoms[i], bounds.heights[i]);
            contentRects[i] = new Rect(0, sourceTops[i], bounds.width, sourceBottoms[i]);
            totalHeight += sourceBottoms[i] - sourceTops[i];
            if (totalHeight > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(WhiteYunScreenshotApp.text(R.string.error_stream_height_limit));
            }
        }
        if (totalHeight <= 0) {
            throw new IllegalArgumentException(WhiteYunScreenshotApp.text(R.string.error_no_frames));
        }
        LongScreenshotStitcher.StitchPlan plan = new LongScreenshotStitcher.StitchPlan(
                overlaps, manualRequired, scores, maxOverlaps, contentRects,
                seamScores, consensusScores, noMovement, seamMessages,
                usedScrollDeltas, expectedOverlaps, matchRects);
        return new SegmentPlan(sourceTops, sourceBottoms, (int) totalHeight, plan);
    }

    static boolean supportsRecentOverlap(
            int[] overlaps,
            boolean[] manualRequired,
            boolean[] noMovement,
            int seamIndex,
            int candidate,
            int score,
            int consensus,
            int seamScore) {
        int median = recentExpectedOverlap(overlaps, manualRequired, noMovement, seamIndex);
        return LongScreenshotStitcher.supportsTrajectoryExpectedOverlap(
                median, candidate, score, consensus, seamScore);
    }

    static int recentExpectedOverlap(
            int[] overlaps,
            boolean[] manualRequired,
            boolean[] noMovement,
            int seamIndex) {
        int[] recent = new int[PATH_RECENT_LIMIT];
        int count = 0;
        for (int i = seamIndex - 1; i >= 1 && count < PATH_RECENT_LIMIT; i--) {
            if (!manualRequired[i] && !noMovement[i] && overlaps[i] > 0) {
                recent[count++] = overlaps[i];
            }
        }
        if (count < PATH_MIN_SUPPORT) {
            return -1;
        }
        Arrays.sort(recent, 0, count);
        int median = recent[count / 2];
        int stable = 0;
        for (int i = 0; i < count; i++) {
            if (Math.abs(recent[i] - median) <= PATH_STABILITY_TOLERANCE) {
                stable++;
            }
        }
        // ponytail: a five-seam median resolves locally repeated chat tiles; a full Top-K path is the upgrade path for deliberate variable-step capture.
        return stable >= 2 ? median : -1;
    }

    private static boolean hasStableSessionTrajectory(
            int[] overlaps,
            boolean[] manualRequired,
            boolean[] noMovement,
            int seamIndex,
            int expectedOverlap) {
        int supported = 0;
        for (int i = seamIndex - 1;
                i >= 1 && i >= seamIndex - PATH_RECENT_LIMIT;
                i--) {
            if (!manualRequired[i]
                    && !noMovement[i]
                    && overlaps[i] > 0
                    && Math.abs(overlaps[i] - expectedOverlap) <= SESSION_PATH_STABILITY_TOLERANCE) {
                supported++;
            }
        }
        // ponytail: require three tightly clustered seams before skipping a global search; this
        // rejects variable-step content while keeping the real long-session 48px retry bounded.
        return supported >= SESSION_PATH_MIN_SUPPORT;
    }

    private static int[] detectStaticInsets(List<File> frameFiles) throws IOException {
        int sampleCount = Math.min(5, frameFiles.size());
        int[] topInsets = new int[Math.max(1, sampleCount - 1)];
        int[] bottomInsets = new int[Math.max(1, sampleCount - 1)];
        int pairCount = 0;
        Bitmap previous = null;
        try {
            for (int sample = 0; sample < sampleCount; sample++) {
                int index = sampleCount == 1
                        ? 0
                        : sample * (frameFiles.size() - 1) / (sampleCount - 1);
                Bitmap current = decode(frameFiles.get(index));
                if (previous != null) {
                    Bitmap old = previous;
                    previous = current;
                    ArrayList<Bitmap> pair = new ArrayList<>(2);
                    pair.add(old);
                    pair.add(current);
                    try {
                        int[] insets = LongScreenshotStitcher.detectStaticInsets(pair);
                        topInsets[pairCount] = insets[0];
                        bottomInsets[pairCount] = insets[1];
                        pairCount++;
                    } finally {
                        old.recycle();
                    }
                } else {
                    previous = current;
                }
            }
            return new int[] {
                    conservativeInset(topInsets, pairCount),
                    conservativeInset(bottomInsets, pairCount)
            };
        } finally {
            if (previous != null) {
                previous.recycle();
            }
        }
    }

    private static int conservativeInset(int[] values, int count) {
        if (count <= 0) {
            return 0;
        }
        Arrays.sort(values, 0, count);
        // ponytail: the smallest distant-pair inset avoids treating chat whitespace as fixed chrome;
        // a per-row motion mask is the upgrade path when fixed chrome itself animates.
        return values[0];
    }

    private static void writePng(
            List<File> frameFiles,
            SegmentPlan segments,
            int width,
            File output,
            ProgressCallback progress) throws IOException {
        File parent = output.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create preview dir");
        }
        ImageInfo imageInfo = new ImageInfo(width, segments.totalHeight, 8, true);
        PngWriter writer = new PngWriter(output, imageInfo, true);
        writer.setCompLevel(PNG_COMPRESSION_LEVEL);
        writer.setFilterType(FilterType.FILTER_ADAPTIVE_FAST);
        ImageLineInt line = new ImageLineInt(imageInfo);
        int blockRows = CROP_BLOCK_ROWS;
        int[] argb = new int[width * blockRows];
        int[] rgba = line.getScanline();
        try {
            for (int i = 0; i < frameFiles.size(); i++) {
                int top = segments.sourceTops[i];
                int bottom = segments.sourceBottoms[i];
                if (top == bottom) {
                    if (progress != null) {
                        progress.onProgress(i + 1, frameFiles.size());
                    }
                    continue;
                }
                Bitmap bitmap = decode(frameFiles.get(i));
                try {
                    for (int blockTop = top; blockTop < bottom; blockTop += blockRows) {
                        int rows = Math.min(blockRows, bottom - blockTop);
                        bitmap.getPixels(argb, 0, width, 0, blockTop, width, rows);
                        for (int row = 0; row < rows; row++) {
                            int source = row * width;
                            scrubRightEdgeIndicators(argb, source, width);
                            for (int x = 0, sample = 0; x < width; x++, source++, sample += 4) {
                                int color = argb[source];
                                rgba[sample] = (color >>> 16) & 0xff;
                                rgba[sample + 1] = (color >>> 8) & 0xff;
                                rgba[sample + 2] = color & 0xff;
                                rgba[sample + 3] = (color >>> 24) & 0xff;
                            }
                            writer.writeRow(line);
                        }
                    }
                } finally {
                    bitmap.recycle();
                }
                if (progress != null) {
                    progress.onProgress(i + 1, frameFiles.size());
                }
            }
            writer.end();
        } catch (IOException | RuntimeException | Error exception) {
            writer.close();
            output.delete();
            throw exception;
        }
    }

    private static void writeCroppedPng(
            BitmapRegionDecoder decoder,
            Rect crop,
            File output) throws IOException {
        File parent = output.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create crop dir");
        }
        ImageInfo imageInfo = new ImageInfo(crop.width(), crop.height(), 8, true);
        PngWriter writer = new PngWriter(output, imageInfo, true);
        writer.setCompLevel(PNG_COMPRESSION_LEVEL);
        writer.setFilterType(FilterType.FILTER_ADAPTIVE_FAST);
        ImageLineInt line = new ImageLineInt(imageInfo);
        int[] argb = new int[crop.width()];
        int[] rgba = line.getScanline();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inScaled = false;
        try {
            for (int top = crop.top; top < crop.bottom; top += CROP_BLOCK_ROWS) {
                int bottom = Math.min(crop.bottom, top + CROP_BLOCK_ROWS);
                Bitmap block = decoder.decodeRegion(
                        new Rect(crop.left, top, crop.right, bottom), options);
                if (block == null
                        || block.getWidth() != crop.width()
                        || block.getHeight() != bottom - top) {
                    if (block != null) {
                        block.recycle();
                    }
                    throw new IOException(WhiteYunScreenshotApp.text(R.string.error_stream_crop_decode));
                }
                try {
                    for (int y = 0; y < block.getHeight(); y++) {
                        block.getPixels(argb, 0, crop.width(), 0, y, crop.width(), 1);
                        for (int x = 0, sample = 0; x < crop.width(); x++, sample += 4) {
                            int color = argb[x];
                            rgba[sample] = (color >>> 16) & 0xff;
                            rgba[sample + 1] = (color >>> 8) & 0xff;
                            rgba[sample + 2] = color & 0xff;
                            rgba[sample + 3] = (color >>> 24) & 0xff;
                        }
                        writer.writeRow(line);
                    }
                } finally {
                    block.recycle();
                }
            }
            writer.end();
        } catch (IOException | RuntimeException | Error exception) {
            writer.close();
            output.delete();
            throw exception;
        }
    }

    private static void publish(File part, File output) throws IOException {
        if ((output.exists() && !output.delete()) || !part.renameTo(output)) {
            throw new IOException(WhiteYunScreenshotApp.text(R.string.error_stream_publish));
        }
    }

    private static void verify(File output, int expectedWidth, int expectedHeight) throws IOException {
        BitmapRegionDecoder decoder = null;
        try {
            decoder = BitmapRegionDecoder.newInstance(output.getAbsolutePath(), false);
            if (decoder.getWidth() != expectedWidth || decoder.getHeight() != expectedHeight) {
                throw new IOException(WhiteYunScreenshotApp.text(R.string.error_stream_size_verify));
            }
            int[] rows = {0, expectedHeight / 2, expectedHeight - 1};
            for (int y : rows) {
                Bitmap sample = decoder.decodeRegion(new Rect(0, y, 1, y + 1), null);
                if (sample == null) {
                    throw new IOException(WhiteYunScreenshotApp.text(R.string.error_stream_region_verify));
                }
                sample.recycle();
            }
        } finally {
            if (decoder != null) {
                decoder.recycle();
            }
        }
    }

    private static FrameBounds readBounds(List<File> files) throws IOException {
        int width = Integer.MAX_VALUE;
        int[] heights = new int[files.size()];
        for (int i = 0; i < files.size(); i++) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(files.get(i).getAbsolutePath(), options);
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                throw new IOException(WhiteYunScreenshotApp.text(
                        R.string.error_stream_read_frame,
                        files.get(i).getName()));
            }
            width = Math.min(width, options.outWidth);
            heights[i] = options.outHeight;
        }
        return new FrameBounds(width, heights);
    }

    private static Bitmap decode(File file) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (bitmap == null) {
            throw new IOException(WhiteYunScreenshotApp.text(
                    R.string.error_stream_decode_frame,
                    file.getName()));
        }
        return bitmap;
    }

    static int monotonicSplit(
            int requestedSplit,
            int overlap,
            Rect previousMatch,
            int previousSourceTop) {
        int boundedOverlap = Math.max(0, overlap);
        int split = clamp(requestedSplit, 0, boundedOverlap);
        int minSplit = clamp(
                previousSourceTop - (previousMatch.bottom - boundedOverlap),
                0,
                boundedOverlap);
        // ponytail: pairwise low-ink seams are retained, but may only move forward so a middle
        // frame becomes explicitly redundant instead of negative-height; a global Top-K path is
        // the upgrade for jointly optimizing every seam.
        return Math.max(split, minSplit);
    }

    private static void validateSegment(int index, int top, int bottom, int frameHeight) {
        if (top < 0 || bottom > frameHeight || bottom < top) {
            throw new IllegalArgumentException(WhiteYunScreenshotApp.text(
                    R.string.error_stream_empty_frame_region,
                    index + 1,
                    top,
                    bottom));
        }
    }

    private static void scrubRightEdgeIndicators(int[] row, int offset, int width) {
        int scrubWidth = clamp(width / 45, EDGE_INDICATOR_MIN_SCRUB_PX, EDGE_INDICATOR_MAX_SCRUB_PX);
        int startX = Math.max(0, width - scrubWidth);
        int referenceX = Math.max(0, startX - 3);
        int reference = row[offset + referenceX];
        int referenceGray = gray(reference);
        for (int x = startX; x < width; x++) {
            int index = offset + x;
            int color = row[index];
            if (referenceGray > 80
                    && gray(color) + 16 < referenceGray
                    && colorDistance(color, reference) >= EDGE_INDICATOR_CONTRAST) {
                row[index] = reference;
            }
        }
    }

    private static int gray(int color) {
        return (((color >> 16) & 0xff) * 30
                + ((color >> 8) & 0xff) * 59
                + (color & 0xff) * 11) / 100;
    }

    private static int colorDistance(int first, int second) {
        int red = Math.abs(((first >> 16) & 0xff) - ((second >> 16) & 0xff));
        int green = Math.abs(((first >> 8) & 0xff) - ((second >> 8) & 0xff));
        int blue = Math.abs((first & 0xff) - (second & 0xff));
        return (red + green + blue) / 3;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static final class Result {
        final File file;
        final LongScreenshotStitcher.StitchPlan plan;
        final int width;
        final int height;

        Result(File file, LongScreenshotStitcher.StitchPlan plan, int width, int height) {
            this.file = file;
            this.plan = plan;
            this.width = width;
            this.height = height;
        }
    }

    private static final class FrameBounds {
        final int width;
        final int[] heights;

        FrameBounds(int width, int[] heights) {
            this.width = width;
            this.heights = heights;
        }
    }

    private static final class SegmentPlan {
        final int[] sourceTops;
        final int[] sourceBottoms;
        final int totalHeight;
        final LongScreenshotStitcher.StitchPlan plan;

        SegmentPlan(
                int[] sourceTops,
                int[] sourceBottoms,
                int totalHeight,
                LongScreenshotStitcher.StitchPlan plan) {
            this.sourceTops = sourceTops;
            this.sourceBottoms = sourceBottoms;
            this.totalHeight = totalHeight;
            this.plan = plan;
        }
    }
}
