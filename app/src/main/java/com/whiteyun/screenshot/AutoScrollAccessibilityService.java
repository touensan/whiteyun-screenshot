package com.whiteyun.screenshot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

public class AutoScrollAccessibilityService extends AccessibilityService {
    private static final String SYSTEM_UI_PACKAGE = "com.android.systemui";
    private static final int UNDEFINED_SCROLL_DELTA = -1;
    private static final float SWIPE_START_FRACTION = 0.78f;
    private static final float SWIPE_END_FRACTION = 0.50f;
    private static final int NORMAL_SWIPE_DURATION_MS = 900;
    private static final int FAST_SWIPE_DURATION_MS = 280;
    private static final int RELEASE_HOLD_DURATION_MS = 320;
    private static final float RELEASE_TAIL_PX = 12f;
    private static volatile AutoScrollAccessibilityService instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Context systemBaseContext;
    private volatile ScrollObserver scrollObserver;
    private String lastScrollSourceKey = "";
    private String lastScrollPackage = "";
    private int lastScrollWindowId = -1;
    private int lastScrollY = UNDEFINED_SCROLL_DELTA;

    interface ScrollCallback {
        void onFinished(boolean completed);
    }

    interface WindowCallback {
        void onCaptured(AutoScrollEvidenceStore.WindowSnapshot snapshot);
    }

    interface ScrollObserver {
        void onScrolled(
                int deltaY,
                boolean hasReliableDelta,
                String packageName,
                int windowId,
                String className);
    }

    static boolean isRunning() {
        return instance != null;
    }

    static boolean isEnabled(Context context) {
        if (Settings.Secure.getInt(
                context.getContentResolver(),
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0) != 1) {
            return false;
        }
        String enabled = Settings.Secure.getString(
                context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) {
            return false;
        }
        String expected = context.getPackageName() + "/" + AutoScrollAccessibilityService.class.getName();
        for (String service : enabled.split(":")) {
            String trimmed = service.trim();
            ComponentName component = ComponentName.unflattenFromString(trimmed);
            if (expected.equalsIgnoreCase(trimmed)
                    || (component != null
                            && context.getPackageName().equals(component.getPackageName())
                            && AutoScrollAccessibilityService.class.getName().equals(component.getClassName()))) {
                return true;
            }
        }
        return false;
    }

    static boolean requestScroll(ScrollCallback callback) {
        return requestScroll(false, callback);
    }

    static boolean requestScroll(boolean reverse, ScrollCallback callback) {
        return requestScroll(reverse, false, callback);
    }

    static boolean requestScroll(boolean reverse, boolean fast, ScrollCallback callback) {
        AutoScrollAccessibilityService service = instance;
        if (service == null) {
            return false;
        }
        service.mainHandler.post(() -> service.dispatchScroll(reverse, fast, callback));
        return true;
    }

    static boolean captureActiveWindow(WindowCallback callback) {
        AutoScrollAccessibilityService service = instance;
        if (service == null) {
            return false;
        }
        service.mainHandler.post(() -> callback.onCaptured(
                AutoScrollEvidenceStore.WindowSnapshot.unavailable(
                        "window content access not requested")));
        return true;
    }

    static boolean setScrollObserver(ScrollObserver observer) {
        AutoScrollAccessibilityService service = instance;
        if (service == null) {
            return false;
        }
        service.resetObservedScrollPosition();
        service.scrollObserver = observer;
        return true;
    }

    static void clearScrollObserver(ScrollObserver observer) {
        AutoScrollAccessibilityService service = instance;
        if (service != null && service.scrollObserver == observer) {
            service.scrollObserver = null;
        }
    }

    static boolean dismissNotificationShade() {
        AutoScrollAccessibilityService service = instance;
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return false;
        }
        service.mainHandler.post(() -> {
            service.performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        });
        return true;
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        String packageName = safeText(event.getPackageName());
        ScrollObserver observer = scrollObserver;
        if (observer == null
                || event.getEventType() != AccessibilityEvent.TYPE_VIEW_SCROLLED
                || getPackageName().equals(packageName)
                || SYSTEM_UI_PACKAGE.equals(packageName)) {
            return;
        }
        int deltaY = event.getScrollDeltaY();
        int deltaX = event.getScrollDeltaX();
        String sourceKey = scrollSourceKey(event);
        int scrollY = event.getScrollY();
        boolean sameSource = packageName.equals(lastScrollPackage)
                && event.getWindowId() == lastScrollWindowId
                && sourceKey.equals(lastScrollSourceKey);
        deltaY = resolveVerticalScrollDelta(deltaY, scrollY, lastScrollY, sameSource);
        boolean reliableY = deltaY != UNDEFINED_SCROLL_DELTA && deltaY != 0;
        boolean reliableX = deltaX != UNDEFINED_SCROLL_DELTA && deltaX != 0;
        lastScrollPackage = packageName;
        lastScrollWindowId = event.getWindowId();
        lastScrollSourceKey = sourceKey;
        lastScrollY = scrollY;
        if ((reliableY && (!reliableX || Math.abs(deltaY) > Math.abs(deltaX)))
                || (!reliableY && !reliableX)) {
            observer.onScrolled(
                    reliableY ? deltaY : 0,
                    reliableY,
                    packageName,
                    event.getWindowId(),
                    sourceKey);
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        scrollObserver = null;
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    private void dispatchScroll(boolean reverse, boolean fast, ScrollCallback callback) {
        dispatchSwipe(reverse, fast, callback);
    }

    private void dispatchSwipe(boolean reverse, boolean fast, ScrollCallback callback) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        float x = metrics.widthPixels / 2f;
        float start = reverse ? SWIPE_END_FRACTION : SWIPE_START_FRACTION;
        float end = reverse ? SWIPE_START_FRACTION : SWIPE_END_FRACTION;
        float startY = metrics.heightPixels * start;
        float endY = metrics.heightPixels * end;
        GestureDescription.StrokeDescription swipe = buildSwipeStroke(x, startY, endY, fast);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(swipe)
                .build();
        boolean accepted = dispatchGesture(
                gesture,
                new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gestureDescription) {
                        dispatchReleaseHold(swipe, x, endY, reverse, callback);
                    }

                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        callback.onFinished(false);
                    }
                },
                mainHandler);
        if (!accepted) {
            callback.onFinished(false);
        }
    }

    private void dispatchReleaseHold(
            GestureDescription.StrokeDescription swipe,
            float x,
            float endY,
            boolean reverse,
            ScrollCallback callback) {
        GestureDescription.StrokeDescription release = buildReleaseStroke(swipe, x, endY, reverse);
        boolean accepted = dispatchGesture(
                new GestureDescription.Builder().addStroke(release).build(),
                new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gestureDescription) {
                        callback.onFinished(true);
                    }

                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        callback.onFinished(false);
                    }
                },
                mainHandler);
        if (!accepted) {
            callback.onFinished(false);
        }
    }

    static GestureDescription.StrokeDescription buildSwipeStroke(
            float x,
            float startY,
            float endY,
            boolean fast) {
        Path path = new Path();
        path.moveTo(x, startY);
        path.lineTo(x, endY);
        // ponytail: a 28%-screen drag keeps ample visual overlap; the continued low-velocity
        // release tail suppresses fling. Per-app adaptive distance is the upgrade path.
        return new GestureDescription.StrokeDescription(
                path,
                0,
                fast ? FAST_SWIPE_DURATION_MS : NORMAL_SWIPE_DURATION_MS,
                true);
    }

    static float swipeDistanceFraction() {
        return Math.abs(SWIPE_START_FRACTION - SWIPE_END_FRACTION);
    }

    static GestureDescription.StrokeDescription buildReleaseStroke(
            GestureDescription.StrokeDescription swipe,
            float x,
            float endY,
            boolean reverse) {
        Path releasePath = new Path();
        releasePath.moveTo(x, endY);
        // ponytail: 12 px guarantees real MOVE samples after coordinate rounding; 1 px left fling velocity on Pixel 9.
        releasePath.lineTo(x, endY + (reverse ? RELEASE_TAIL_PX : -RELEASE_TAIL_PX));
        return swipe.continueStroke(releasePath, 0, RELEASE_HOLD_DURATION_MS, false);
    }

    private static String scrollSourceKey(AccessibilityEvent event) {
        return safeText(event.getClassName());
    }

    static int resolveVerticalScrollDelta(
            int reportedDelta,
            int scrollY,
            int previousScrollY,
            boolean sameSource) {
        if (sameSource
                && scrollY != UNDEFINED_SCROLL_DELTA
                && previousScrollY != UNDEFINED_SCROLL_DELTA) {
            // ponytail: absolute scroll positions telescope correctly across animated WebView events; node anchors replace this when the tree is available.
            return scrollY - previousScrollY;
        }
        return reportedDelta;
    }

    private void resetObservedScrollPosition() {
        lastScrollSourceKey = "";
        lastScrollPackage = "";
        lastScrollWindowId = -1;
        lastScrollY = UNDEFINED_SCROLL_DELTA;
    }

    private static String safeText(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    @Override
    protected void attachBaseContext(Context base) {
        systemBaseContext = base;
        super.attachBaseContext(AppLocale.forTag(base, AppLocale.currentTag(base)));
    }

    @Override
    public Resources getResources() {
        return systemBaseContext == null
                ? super.getResources()
                : AppLocale.forTag(systemBaseContext, AppLocale.currentTag(systemBaseContext)).getResources();
    }
}
