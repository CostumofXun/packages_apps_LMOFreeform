package com.libremobileos.freeform.server;

import static android.content.Context.CONTEXT_IGNORE_SECURITY;
import static android.content.Context.CONTEXT_INCLUDE_CODE;
import static android.os.Process.SYSTEM_UID;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManagerInternal;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Slog;
import android.view.Display;
import android.view.Surface;

import java.util.List;
import java.util.Map;

import com.libremobileos.freeform.ILMOFreeformDisplayCallback;
import com.libremobileos.freeform.ILMOFreeformUIService;
import com.libremobileos.freeform.server.ui.FreeformWindowManager;

public class LMOFreeformUIService extends ILMOFreeformUIService.Stub {

    private static final String TAG = "LMOFreeform/LMOFreeformUIService";
    private static final String SERVICE_NAME = "lmo_freeform";

    private Context systemContext = null;
    private DisplayManagerInternal displayManager = null;
    private LMOFreeformService lmoFreeformService = null;
    // private Handler uiHandler = null;
    private Handler handler = new Handler();

    public LMOFreeformUIService(Context context, DisplayManagerInternal displayManager, LMOFreeformService lmoFreeformService) {
        if (null == context || null == displayManager || null == lmoFreeformService) return;

        this.systemContext = context;
        this.displayManager = displayManager;
        this.lmoFreeformService = lmoFreeformService;
        // this.uiHandler = displayManager.getUiHandler();
        // this.handler = displayManager.getHandler();

        SystemServiceHolder.init();
        FreeformWindowManager.resetActiveWindowSetting(context);
        try {
            ServiceManager.addService(SERVICE_NAME, this);
            Map<String, IBinder> cache = new ArrayMap<>();
            cache.put(SERVICE_NAME, this);
            ServiceManager.initServiceCache(cache);
            Slog.i(TAG, "add SystemService: " + ServiceManager.getService(SERVICE_NAME));
        } catch (Exception e) {
            Slog.e(TAG, "add " + SERVICE_NAME + " service failed: " + e);
        }
    }

    @Override
    public void startAppInFreeform(
            String packageName, String activityName, int userId, int taskId,
            PendingIntent pendingIntent, int width, int height, int densityDpi) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        Slog.d(TAG, "startAppInLMOFreeform: " + packageName + "/" + activityName + ", taskId=" + taskId);
        // 1. If this app is already open as an LMOFreeform floating window (e.g. opened before
        //    toggling Desktop Mode), un-hang / raise it rather than duplicating.
        if (FreeformWindowManager.focusExistingWindow(packageName, userId)) {
            return;
        }
        // 2. Hybrid Smart Sidebar (Opsi 2): when Desktop Mode is enabled, open Sidebar apps as
        //    native Desktop Mode freeform windows on Display 0 so they share Pin, Intellihide,
        //    layer ordering, and save RAM/GPU. In Tablet mode / games, use LMOFreeform overlays.
        if (isDesktopModeEnabled()) {
            if (packageName != null && focusExistingDesktopTaskIfOpen(packageName, userId)) {
                return;
            }
            if (launchAppInDesktopFreeform(packageName, activityName, userId, pendingIntent)) {
                return;
            }
        }
        FreeformWindowManager.addWindow(
                handler, systemContext,
                packageName, activityName, userId, taskId, pendingIntent,
                width, height, densityDpi);
    }

    private boolean isDesktopModeEnabled() {
        final long ident = Binder.clearCallingIdentity();
        try {
            return Settings.Secure.getIntForUser(
                    systemContext.getContentResolver(), "desktop_mode_enabled", 0,
                    UserHandle.USER_CURRENT) != 0;
        } catch (Exception e) {
            Slog.w(TAG, "Failed to read desktop_mode_enabled", e);
            return false;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private boolean launchAppInDesktopFreeform(
            String packageName, String activityName, int userId, PendingIntent pendingIntent) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            final ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
            options.setLaunchWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM);
            options.setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            if (pendingIntent != null) {
                pendingIntent.send(systemContext, 0, null, null, null, null, options.toBundle());
                Slog.i(TAG, "Hybrid Sidebar launched PendingIntent in Desktop freeform: "
                        + packageName);
                return true;
            }
            Intent launchIntent;
            if (activityName != null && !activityName.isEmpty()) {
                launchIntent = new Intent(Intent.ACTION_MAIN);
                launchIntent.addCategory(Intent.CATEGORY_LAUNCHER);
                launchIntent.setComponent(new ComponentName(packageName, activityName));
            } else {
                final PackageManager pm = systemContext.getPackageManager();
                launchIntent = pm.getLaunchIntentForPackage(packageName);
                if (launchIntent == null) {
                    return false;
                }
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            systemContext.startActivityAsUser(
                    launchIntent, options.toBundle(), UserHandle.of(userId));
            Slog.i(TAG, "Hybrid Sidebar launched native Desktop freeform: "
                    + packageName + "/" + activityName);
            return true;
        } catch (Exception e) {
            Slog.w(TAG, "launchAppInDesktopFreeform failed for " + packageName
                    + "; falling back to LMOFreeform overlay", e);
            return false;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private boolean focusExistingDesktopTaskIfOpen(String packageName, int userId) {
        final long ident = Binder.clearCallingIdentity();
        try {
            final boolean desktopModeEnabled = Settings.Secure.getIntForUser(
                    systemContext.getContentResolver(), "desktop_mode_enabled", 0,
                    UserHandle.USER_CURRENT) != 0;
            if (!desktopModeEnabled || SystemServiceHolder.activityTaskManager == null) {
                return false;
            }
            final List<ActivityManager.RunningTaskInfo> tasks =
                    SystemServiceHolder.activityTaskManager.getTasks(
                            30, false /* filterOnlyVisibleRecents */,
                            false /* keepIntentExtra */, Display.DEFAULT_DISPLAY);
            if (tasks == null) {
                return false;
            }
            for (ActivityManager.RunningTaskInfo task : tasks) {
                if (task == null || task.displayId != Display.DEFAULT_DISPLAY) continue;
                if (task.userId != userId) continue;
                if (task.getActivityType() != WindowConfiguration.ACTIVITY_TYPE_STANDARD) continue;
                final String basePkg = task.baseActivity != null
                        ? task.baseActivity.getPackageName() : null;
                final String topPkg = task.topActivity != null
                        ? task.topActivity.getPackageName() : null;
                if (packageName.equals(basePkg) || packageName.equals(topPkg)) {
                    Slog.i(TAG, "App " + packageName + " already open in Desktop Mode (taskId="
                            + task.taskId + "); focusing existing Desktop task instead of duplicating.");
                    SystemServiceHolder.activityTaskManager.startActivityFromRecents(
                            task.taskId, null);
                    SystemServiceHolder.activityTaskManager.setFocusedTask(task.taskId);
                    return true;
                }
            }
        } catch (Exception e) {
            Slog.w(TAG, "focusExistingDesktopTaskIfOpen failed for " + packageName, e);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return false;
    }

    @Override
    public void removeFreeform(String freeformId) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        FreeformWindowManager.removeWindow(freeformId, true /*close*/);
    }

    @Override
    public void createFreeformInUser(
            String name, int width, int height, int densityDpi, float refreshRate,
            long presentationDeadlineNanos, boolean secure, boolean ownContentOnly,
            boolean shouldShowSystemDecorations, Surface surface,
            ILMOFreeformDisplayCallback callback
    ) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.createFreeformLocked(
                name, callback,
                width, height, densityDpi,
                secure, ownContentOnly, shouldShowSystemDecorations,
                surface, refreshRate, presentationDeadlineNanos
        );
    }

    @Override
    public void resizeFreeform(IBinder appToken, int width, int height, int densityDpi) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.resizeFreeform(appToken, width, height, densityDpi);
    }

    @Override
    public void releaseFreeform(IBinder appToken) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.releaseFreeform(appToken);
    }

    @Override
    public boolean ping() {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        // need inputManager is not null
        return lmoFreeformService.isRunning();
    }
}
