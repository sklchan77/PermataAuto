package my.app.permata.auto;

import static android.accessibilityservice.GestureDescription.getMaxGestureDuration;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.MotionEvent.ACTION_CANCEL;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_MOVE;
import static android.view.MotionEvent.ACTION_POINTER_DOWN;
import static android.view.MotionEvent.ACTION_POINTER_UP;
import static android.view.MotionEvent.ACTION_UP;
import static android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED;
import static android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
import static android.view.accessibility.AccessibilityEvent.WINDOWS_CHANGE_ADDED;
import static android.view.accessibility.AccessibilityEvent.WINDOWS_CHANGE_REMOVED;
import static android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION;
import static android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import my.app.permata.PermataApplication;
import my.app.utils.log.Log;

public class AccessibilityEventDispatcherService extends AccessibilityService {
    private static String clickOnButton;
    public static boolean isConsentGranted = false;
    private static AccessibilityEventDispatcherService instance;

    private static volatile String lastActivePackage = null;
    private static volatile String lastStubbornReclaimPkg = null;
    private static volatile long lastStubbornReclaimUptime = 0L;
    private static final long STUBBORN_RECLAIM_COOLDOWN_MS = 5000L;
    public static volatile boolean isInjectingBack = false;

    private static long lastActiveBtTime = 0;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<Integer> windowIds =
            (VERSION.SDK_INT < VERSION_CODES.TIRAMISU) ? Collections.emptySet() : new HashSet<>();
    private final Path path = new Path();
    private GestureDescription.Builder gb;
    private Pointer[] pointers = new Pointer[]{new Pointer()};

    private static final Set<String> SCROLLER_APPS = new HashSet<>(Arrays.asList(
            "com.ss.android.ugc.trill",
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.instagram.android",
            "com.instagram.barcelona",
            "com.facebook.katana",
            "com.facebook.lite",
            "com.google.android.youtube",
            "com.xingin.xhs",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "com.kwai.video",
            "tv.danmaku.bili",
            "com.reddit.frontpage",
            "com.snapchat.android",
            "com.twitter.android"
    ));

    private static final Set<String> STUBBORN_APPS = new HashSet<>(Arrays.asList(
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.instagram.android",
            "com.snapchat.android"
    ));

    // Full-Screen Mirroring (MirrorServiceFS) serialized continuous drag engine
    private static final long DRAG_IDLE_TIMEOUT_MS = 1500L;
    private static final long DRAG_CENTER_HOLD_MS = 35L;
    private static final long DRAG_ANCHORED_HOLD_MS = 110L;
    private static final long DRAG_MIN_SEGMENT_MS = 32L;
    private static final long DRAG_MAX_SEGMENT_MS = 120L;
    private static final long DRAG_CENTER_LIFT_MS = 25L;
    private static final long DRAG_ANCHORED_SETTLE_LIFT_MS = 75L;

    private static volatile boolean nextDragAnchored = false;

    private long dragSessionId = 0L;
    private boolean currentDragAnchored = false;
    private boolean isDragDispatching = false;
    private StrokeDescription activeDragStroke = null;
    private float lastDragX;
    private float lastDragY;
    private boolean hasPendingMove = false;
    private float pendingMoveX;
    private float pendingMoveY;
    private boolean pendingUp = false;

    private boolean wasBtMediaSinkConnected = false;
    @Nullable private AudioDeviceCallback btAudioDeviceCallback;

    private static boolean isCarUiWithoutMirroring() {
        PermataApplication app = PermataApplication.get();
        return app != null && app.isConnectedToAuto() && !app.isMirroringMode();
    }

    private final Runnable deferredReclaimCheckRunnable = () -> {
        if (!isCarSessionActive() || isCarUiWithoutMirroring()) return;
        String visibleStubbornPkg = resolveStrictlyVisibleStubbornApp();
        if (visibleStubbornPkg != null) {
            lastActivePackage = visibleStubbornPkg;
            lastStubbornReclaimPkg = visibleStubbornPkg;
            lastStubbornReclaimUptime = SystemClock.uptimeMillis();
            Log.w("[WATCHDOG_TELEMETRY] Active Stubborn App on BT/Unlock: "
                    + visibleStubbornPkg + ". Firing Aggressive Reclaim!");
            fireAggressiveReclaimIntent();
        }
    };

    private final BroadcastReceiver userPresentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                if (isCarSessionActive() && !isCarUiWithoutMirroring()) {
                    mainHandler.removeCallbacks(deferredReclaimCheckRunnable);
                    mainHandler.postDelayed(deferredReclaimCheckRunnable, 250L);
                }
            }
        }
    };

    public static void setNextDragAnchored(boolean anchored) {
        nextDragAnchored = anchored;
    }

    private final Runnable dragIdleWatchdog = () -> {
        if (VERSION.SDK_INT >= VERSION_CODES.O) {
            forceLiftActiveDrag("IDLE_TIMEOUT_1500MS");
        }
    };

    private final BroadcastReceiver commandReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if ("my.app.permata.ACTION_GLOBAL_BACK".equals(intent.getAction())) {
                performGlobalAction(GLOBAL_ACTION_BACK);
            } else if ("my.app.permata.ACTION_GLOBAL_HOME".equals(intent.getAction())) {
                performGlobalAction(GLOBAL_ACTION_HOME);
            } else if ("my.app.permata.ACTION_GLOBAL_RECENT".equals(intent.getAction())) {
                performGlobalAction(GLOBAL_ACTION_RECENTS);
            }
        }
    };

    public static boolean isAvailable() {
        return instance != null;
    }

    public static boolean isStubbornAppStrictlyVisible() {
        var ds = instance;
        return ds != null && ds.resolveStrictlyVisibleStubbornApp() != null;
    }

    public static boolean isCallOrRingtoneActive(@Nullable AudioManager am) {
        if (am == null) return false;
        try {
            int mode = am.getMode();
            return mode == AudioManager.MODE_IN_CALL
                    || mode == AudioManager.MODE_IN_COMMUNICATION
                    || mode == AudioManager.MODE_RINGTONE;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean hasActiveBluetoothMediaSink(@Nullable AudioManager am) {
        if (am == null) return false;
        try {
            if (VERSION.SDK_INT >= VERSION_CODES.M) {
                AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (outputs != null) {
                    for (AudioDeviceInfo dev : outputs) {
                        if (dev != null && isBtMediaSinkType(dev.getType())) {
                            return true;
                        }
                    }
                }
            }
            return am.isBluetoothA2dpOn();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isBtMediaSinkType(int type) {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true;
        if (VERSION.SDK_INT >= VERSION_CODES.S) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                return true;
            }
        }
        if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
            if (type == AudioDeviceInfo.TYPE_BLE_BROADCAST) {
                return true;
            }
        }
        return false;
    }

    public static String getLastActivePackage() {
        var ds = instance;
        if (ds != null) {
            String livePkg = ds.resolveTopApplicationPackage();
            if (livePkg != null) {
                lastActivePackage = livePkg;
                return livePkg;
            }
        }
        return lastActivePackage;
    }

    @Nullable
    private String resolveTopApplicationPackage() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null || windows.isEmpty()) return null;

            List<AccessibilityWindowInfo> appWindows = new ArrayList<>();
            for (AccessibilityWindowInfo w : windows) {
                if (w == null) continue;
                if ((VERSION.SDK_INT >= VERSION_CODES.R) && (w.getDisplayId() != DEFAULT_DISPLAY)) continue;
                if (w.getType() == TYPE_APPLICATION) {
                    appWindows.add(w);
                }
            }
            if (appWindows.isEmpty()) return null;

            appWindows.sort((a, b) -> Integer.compare(b.getLayer(), a.getLayer()));

            String topPkg = null;
            int checked = 0;
            for (AccessibilityWindowInfo w : appWindows) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                String pkg = null;
                try {
                    CharSequence p = root.getPackageName();
                    if (p != null) pkg = p.toString();
                } finally {
                    root.recycle();
                }
                if (pkg == null || isIgnoredOverlay(pkg) || isCurrentImePackage(pkg)) continue;

                if (checked == 0 && pkg.equals(getPackageName())) {
                    return pkg;
                }
                if (topPkg == null) topPkg = pkg;
                if (SCROLLER_APPS.contains(pkg)) {
                    return pkg;
                }
                if (++checked >= 2) break;
            }
            return topPkg;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Strict 6-gate check used ONLY for BT/Unlock/Post-Duck reclaim safety:
     * 1. Not in Android Auto MainCarActivity mode (auto && !mirror)
     * 2. Screen must be interactive (unless mirroring)
     * 3. Keyguard must be unlocked
     * 4. No active phone/VoIP call or ringtone
     * 5. Live window stack on DEFAULT_DISPLAY must contain a stubborn app
     * 6. No fullscreen non-stubborn app (Launcher, WhatsApp, Facebook, Permata, etc.) may occlude it
     */
    @Nullable
    private String resolveStrictlyVisibleStubbornApp() {
        try {
            if (isCarUiWithoutMirroring()) {
                return null;
            }

            PermataApplication app = PermataApplication.get();
            boolean mirroring = app != null && app.isMirroringMode();

            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (!mirroring && pm != null && !pm.isInteractive()) {
                return null;
            }

            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                return null;
            }

            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (isCallOrRingtoneActive(am)) {
                return null;
            }

            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null || windows.isEmpty()) return null;

            List<AccessibilityWindowInfo> appWindows = new ArrayList<>();
            for (AccessibilityWindowInfo w : windows) {
                if (w == null) continue;
                if ((VERSION.SDK_INT >= VERSION_CODES.R) && (w.getDisplayId() != DEFAULT_DISPLAY)) continue;
                if (w.getType() == TYPE_APPLICATION) {
                    appWindows.add(w);
                }
            }
            if (appWindows.isEmpty()) return null;

            appWindows.sort((a, b) -> Integer.compare(b.getLayer(), a.getLayer()));

            DisplayMetrics dm = getResources().getDisplayMetrics();
            int fullW = (int) (dm.widthPixels * 0.85f);
            int fullH = (int) (dm.heightPixels * 0.85f);
            Rect bounds = new Rect();

            int checkedApps = 0;
            for (AccessibilityWindowInfo w : appWindows) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                String pkg = null;
                try {
                    CharSequence p = root.getPackageName();
                    if (p != null) pkg = p.toString();
                } finally {
                    root.recycle();
                }
                if (pkg == null || "android".equals(pkg) || pkg.contains("systemui") || isCurrentImePackage(pkg)) {
                    continue;
                }
                if (mirroring && pkg.equals(getPackageName())) {
                    continue;
                }

                if (isStubbornNativeApp(pkg)) {
                    w.getBoundsInScreen(bounds);
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return pkg;
                    }
                    continue;
                }

                w.getBoundsInScreen(bounds);
                if (fullW > 0 && fullH > 0 && bounds.width() >= fullW && bounds.height() >= fullH) {
                    return null;
                }

                if (!isIgnoredOverlay(pkg) && ++checkedApps >= 2) {
                    break;
                }
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void fireAggressiveReclaimIntent() {
        Intent reclaimIntent = new Intent(this, my.app.permata.media.service.PermataMediaService.class);
        reclaimIntent.setAction("my.app.permata.action.AGGRESSIVE_RECLAIM");
        try {
            startService(reclaimIntent);
        } catch (Exception ignored) {}
    }

    public static void abortActiveGesture() {
        var ds = instance;
        if (ds == null || VERSION.SDK_INT < VERSION_CODES.O) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ds.forceLiftActiveDrag("EXTERNAL_ABORT");
        } else {
            ds.mainHandler.post(() -> ds.forceLiftActiveDrag("EXTERNAL_ABORT"));
        }
    }

    static int getWindowCount() {
        var ds = instance;
        if (ds == null) return -1;
        return (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) ? ds.windowIds.size() :
                ds.listWindows().size();
    }

    static void autoClickOnButton(@Nullable String text) {
        clickOnButton = text;
    }

    public static boolean dispatchBack() {
        var ds = instance;
        if (ds == null) return false;
        return ds.performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public static boolean dispatchUniversalBack() {
        var ds = instance;
        if (ds == null) return false;

        if (PermataApplication.get().isMirroringMode()) {
            my.app.permata.auto.MirrorDisplay md = my.app.permata.auto.MirrorDisplay.getActiveInstance();
            if (md != null) {
                long now = android.os.SystemClock.uptimeMillis();

                try {
                    md.motionEvent(now, now, android.view.MotionEvent.ACTION_DOWN, 1f, 1f);
                    md.motionEvent(now, now + 10, android.view.MotionEvent.ACTION_UP, 1f, 1f);
                } catch (Exception ignored) {}

                android.view.KeyEvent down = new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK, 0);
                android.view.KeyEvent up = new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK, 0);

                boolean injected = false;
                String[] methods = {"keyEvent", "injectKeyEvent", "dispatchKeyEvent", "sendKeyEvent", "injectInputEvent"};
                for (String mName : methods) {
                    try {
                        java.lang.reflect.Method m = md.getClass().getMethod(mName, android.view.KeyEvent.class);
                        m.invoke(md, down);
                        m.invoke(md, up);
                        injected = true;
                        break;
                    } catch (Exception ignored) {}
                    try {
                        java.lang.reflect.Method m = md.getClass().getMethod(mName, android.view.InputEvent.class);
                        m.invoke(md, down);
                        m.invoke(md, up);
                        injected = true;
                        break;
                    } catch (Exception ignored) {}
                }
                if (injected) return true;
            }
        }

        dispatchTap(1f, 1f);

        isInjectingBack = true;
        boolean success = ds.performGlobalAction(GLOBAL_ACTION_BACK);
        ds.mainHandler.postDelayed(() -> isInjectingBack = false, 300);
        return success;
    }

    public static boolean dispatchGodModeSwipe(boolean up) {
        var ds = instance;
        if (ds == null || VERSION.SDK_INT < VERSION_CODES.N) return false;

        try { MirrorDisplay.notifyInjectedTouch(); } catch (Exception ignored) {}

        DisplayMetrics metrics = ds.getResources().getDisplayMetrics();
        float actionX = metrics.widthPixels * 0.50f;
        float centerY = metrics.heightPixels * 0.50f;
        float span = metrics.heightPixels * 0.20f;

        float yStart = up ? (centerY - span / 2f) : (centerY + span / 2f);
        float yEnd = up ? (centerY + span / 2f) : (centerY - span / 2f);
        long duration = up ? 90L : 70L;

        Path swipePath = new Path();
        swipePath.moveTo(actionX, yStart);
        swipePath.lineTo(actionX, yEnd);

        GestureDescription.Builder gestureBuilder = new GestureDescription.Builder();
        gestureBuilder.addStroke(new StrokeDescription(swipePath, 0L, duration));

        final String dirLabel = up ? "PREV" : "NEXT";
        return ds.dispatchGesture(
                gestureBuilder.build(),
                new GestureResultCallback() {
                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        PermataApplication app = PermataApplication.get();
                        if (app == null || !app.isMirroringMode()) {
                            Log.w("[NATIVE_SWIPE] OS cancelled injected swipe gesture | dir=" + dirLabel);
                        }
                    }
                },
                ds.mainHandler
        );
    }

    static boolean dispatchHome() {
        var ds = instance;
        if (ds == null) return false;
        return ds.performGlobalAction(GLOBAL_ACTION_HOME);
    }

    static boolean dispatchRecent() {
        var ds = instance;
        if (ds == null) return false;
        return ds.performGlobalAction(GLOBAL_ACTION_RECENTS);
    }

    static boolean dispatchTap(float x, float y) {
        var ds = instance;
        if ((VERSION.SDK_INT < VERSION_CODES.N) || (ds == null)) return false;
        if ((x < 0f) || (y < 0f)) return true;
        ds.path.reset();
        ds.path.moveTo(x, y);
        var gb = new GestureDescription.Builder().addStroke(new StrokeDescription(ds.path, 0L, 1L));
        return ds.dispatchGesture(gb.build(), null, null);
    }

    static boolean dispatchScale(float x, float y, float diff) {
        var ds = instance;
        if ((VERSION.SDK_INT < VERSION_CODES.O) || (ds == null)) return false;
        if ((x < 0f) || (y < 0f)) return true;
        var path = ds.path;
        var dur = 100L;
        if (diff > 0) {
            path.reset();
            path.moveTo(x, y);
            path.lineTo(x - diff, y);
            ds.addStroke(new StrokeDescription(path, 0L, dur, false));
            path.reset();
            path.moveTo(x + 10, y);
            path.lineTo(x + diff + 10, y);
            ds.addStroke(new StrokeDescription(path, 0L, dur, false));
        } else {
            path.reset();
            path.moveTo(x + diff, y);
            path.lineTo(x, y);
            ds.addStroke(new StrokeDescription(path, 0L, dur, false));
            path.reset();
            path.moveTo(x - diff + 10, y);
            path.lineTo(x + 10