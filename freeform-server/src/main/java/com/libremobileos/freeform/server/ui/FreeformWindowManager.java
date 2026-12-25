package com.libremobileos.freeform.server.ui;

import static com.libremobileos.freeform.server.Debug.dlog;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.os.Binder;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Slog;

import java.util.LinkedHashMap;
import java.util.Map;

public class FreeformWindowManager {
    private static final int MAX_CONCURRENT_WINDOWS = 3;
    private static final LinkedHashMap<String, FreeformWindow> freeformWindows =
            new LinkedHashMap<>(MAX_CONCURRENT_WINDOWS);
    private static final String TAG = "FreeformWindowManager";
    public static final String SETTING_ACTIVE_WINDOWS = "lmo_freeform_active_windows";
    private static volatile int sLastActiveState = -1;
    private static Context sSystemContext = null;

    public static void resetActiveWindowSetting(Context context) {
        if (context == null) return;
        sSystemContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        writeActiveWindowSetting(sSystemContext, 0);
    }

    public static void updateActiveWindowSetting(Context context) {
        if (context != null) {
            sSystemContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
        }
        final Context ctx = sSystemContext;
        if (ctx == null) return;
        boolean hasActive = false;
        synchronized (freeformWindows) {
            for (FreeformWindow window : freeformWindows.values()) {
                if (window != null && window.isActiveOverlayForTaskbar()) {
                    hasActive = true;
                    break;
                }
            }
        }
        writeActiveWindowSetting(ctx, hasActive ? 1 : 0);
    }

    private static void writeActiveWindowSetting(Context context, int newState) {
        if (sLastActiveState == newState) {
            return;
        }
        sLastActiveState = newState;
        final long ident = Binder.clearCallingIdentity();
        try {
            Settings.Secure.putIntForUser(
                    context.getContentResolver(),
                    SETTING_ACTIVE_WINDOWS,
                    newState,
                    UserHandle.USER_CURRENT);
        } catch (Exception e) {
            Slog.w(TAG, "Failed to update " + SETTING_ACTIVE_WINDOWS + "=" + newState, e);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static int getWindowCount() {
        synchronized (freeformWindows) {
            return freeformWindows.size();
        }
    }

    public static void markWindowAsFront(String freeformId) {
        if (freeformId == null) return;
        synchronized (freeformWindows) {
            FreeformWindow w = freeformWindows.remove(freeformId);
            if (w != null) {
                freeformWindows.put(freeformId, w);
            }
        }
    }

    /**
     * Raises [target] above sibling windows within its own layer class (pinned TYPE_SYSTEM_ALERT
     * or unpinned TYPE_APPLICATION_OVERLAY) only if another window of that same layer class is
     * currently ordered above it.
     */
    public static void bringWindowToFrontIfNeeded(FreeformWindow target) {
        if (target == null) return;
        final String targetId = target.getFreeformId();
        final boolean targetPinned = target.getFreeformConfig().isPinned();
        boolean needsRaise = false;
        synchronized (freeformWindows) {
            String topIdInLayer = null;
            for (Map.Entry<String, FreeformWindow> entry : freeformWindows.entrySet()) {
                FreeformWindow w = entry.getValue();
                if (w != null && w.getFreeformConfig().isPinned() == targetPinned) {
                    topIdInLayer = entry.getKey();
                }
            }
            if (topIdInLayer != null && !topIdInLayer.equals(targetId)) {
                needsRaise = true;
            }
        }
        if (needsRaise) {
            target.bringToFront();
        }
    }

    public static boolean focusExistingWindow(String packageName, int userId) {
        if (packageName == null) return false;
        synchronized (freeformWindows) {
            for (FreeformWindow window : freeformWindows.values()) {
                if (window != null && window.matchesPackage(packageName, userId)) {
                    dlog(TAG, "focusExistingWindow: bringing existing floating window to front for "
                            + packageName + " userId=" + userId);
                    window.bringToFront();
                    return true;
                }
            }
        }
        return false;
    }

    public static void addWindow(
            Handler handler, Context context,
            String packageName, String activityName, int userId, int taskId,
            PendingIntent pendingIntent, int width, int height, int densityDpi) {
        if (context != null) {
            sSystemContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
        }
        if (focusExistingWindow(packageName, userId)) {
            return;
        }
        AppConfig appConfig = new AppConfig(packageName, activityName, pendingIntent, userId, taskId);
        FreeformConfig freeformConfig = new FreeformConfig(width, height, densityDpi);
        FreeformWindow window = new FreeformWindow(handler, context, appConfig, freeformConfig);
        dlog(TAG, "addWindow: " + packageName + "/" + activityName + ", freeformId=" + window.getFreeformId()
                + ", existing freeformWindows=" + freeformWindows);
        synchronized (freeformWindows) {
            FreeformWindow oldWindow = freeformWindows.get(window.getFreeformId());
            if (oldWindow != null) {
                oldWindow.close();
                oldWindow.destroy("addWindow", false);
            }
            // Cap concurrent virtual-display overlays at MAX_CONCURRENT_WINDOWS to protect
            // 4 GB RAM / GPU memory; evict oldest unpinned window first.
            while (freeformWindows.size() >= MAX_CONCURRENT_WINDOWS) {
                String victimId = null;
                String fallbackOldestId = null;
                for (Map.Entry<String, FreeformWindow> entry : freeformWindows.entrySet()) {
                    if (fallbackOldestId == null) {
                        fallbackOldestId = entry.getKey();
                    }
                    FreeformWindow candidate = entry.getValue();
                    if (candidate != null && !candidate.getFreeformConfig().isPinned()) {
                        victimId = entry.getKey();
                        break;
                    }
                }
                if (victimId == null) {
                    victimId = fallbackOldestId;
                }
                if (victimId == null) {
                    break;
                }
                FreeformWindow victim = freeformWindows.remove(victimId);
                if (victim != null) {
                    Slog.i(TAG, "Evicting oldest LMOFreeform window for cap="
                            + MAX_CONCURRENT_WINDOWS + ": " + victimId);
                    victim.close();
                    victim.destroy("maxConcurrentCap", false);
                }
            }
            freeformWindows.put(window.getFreeformId(), window);
        }
        updateActiveWindowSetting(context);
    }

    /**
     * @param freeformId packageName,activityName,userId
     */
    public static void removeWindow(String freeformId, Boolean close) {
        FreeformWindow removedWindow;
        synchronized (freeformWindows) {
            removedWindow = freeformWindows.remove(freeformId);
        }
        if (close && removedWindow != null)
            removedWindow.close();
        updateActiveWindowSetting(removedWindow != null ? removedWindow.getContext() : null);
    }

    public static void removeWindow(String freeformId) {
        removeWindow(freeformId, false /*close*/);
    }
}
