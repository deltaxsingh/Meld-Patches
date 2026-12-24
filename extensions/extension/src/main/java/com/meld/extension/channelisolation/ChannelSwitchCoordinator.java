package com.meld.extension.channelisolation;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Coordinates the live channel-switching lifecycle in Meld and Metrolist:
 * <ol>
 *   <li>Detects channel switches when {@code AuthManager.syncToInnerTube} commits a new session.</li>
 *   <li>Stops active audio playback and clears/swaps the playback queue immediately.</li>
 *   <li>Commits the active channel boundary, flushes settings, closes the old Room database, and
 *       resets database-backed Koin singletons so the next lookup opens the new channel's DB.</li>
 *   <li>Refreshes cached {@code Settings.Preference} delegates and reloads {@code SongLikeState}.</li>
 *   <li>Clears the Activity's {@code ViewModelStore} and calls {@code Activity.recreate()} so Home,
 *       Library, Playlists, Search history, and Listening history reload live without killing the
 *       app process.</li>
 * </ol>
 */
@SuppressWarnings("unused")
public final class ChannelSwitchCoordinator {
    private static final String TAG = "MeldChannelSwitch";

    private static final Set<String> KOIN_CLASSES_TO_RESET = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.metrolist.shared.db.MusicDatabase",
            "com.metrolist.shared.db.MusicDatabase_Impl",
            "com.metrolist.shared.db.daos.DatabaseDao",
            "com.metrolist.shared.db.daos.DatabaseDao_Impl",
            "com.metrolist.android.data.PlayHistoryRepository",
            "com.metrolist.android.playback.AudioCacheManager",
            "com.metrolist.android.playback.SongDownloadManager",
            "com.metrolist.android.playback.PlayerConnection",
            "com.metrolist.android.widget.PlaylistWidgetManager",
            "com.metrolist.android.widget.MetrolistWidgetManager",
            "com.metrolist.shared.viewmodels.PlayerViewModel",
            "com.metrolist.shared.youtube.playback.LocalAudioSource"
    )));

    private ChannelSwitchCoordinator() {
    }

    /**
     * Hooked into {@code AuthManager.syncToInnerTube(cookie, visitorData, dataSyncId, authUser, useLoginForBrowse)}.
     */
    public static void onSessionSynced(String dataSyncId, String authUser) {
        try {
            ChannelIsolationManager.onSessionSynced(dataSyncId, authUser);
        } catch (Throwable t) {
            Log.e(TAG, "Error handling session sync", t);
        }
    }

    /**
     * Hooked into {@code LoginScreen$finalizeLogin} right before the {@code isSwitchingChannel}
     * navigation/relaunch branch.
     *
     * @param context            Activity or application context from LoginScreen.
     * @param isSwitchingChannel {@code true} when invoked from the in-app channel switcher flow.
     */
    public static void onLoginFinalized(Context context, boolean isSwitchingChannel) {
        if (context != null) {
            ChannelIsolationManager.init(context);
        }
        final Context effectiveCtx = (context != null) ? context : ChannelIsolationManager.getAppContext();
        if (effectiveCtx == null) {
            return;
        }

        // Only perform the full isolation teardown/reload if the active channel actually changed.
        if (!ChannelIsolationManager.hasPendingChannelSwitch()) {
            return;
        }

        try {
            // 1. Immediately stop active playback and clear/swap the playback queue.
            stopPlaybackAndService(effectiveCtx);

            // 2. Flush current settings so the old channel's state is persisted cleanly.
            Object settingsShared = getSettingsSharedInstance();
            flushSettings(settingsShared);

            // 3. Commit the new channel boundary so subsequent DB & preference reads target it.
            ChannelIsolationManager.commitPendingChannel();

            // 4. Close the old MusicDatabase and invalidate DB-dependent Koin singletons.
            resetDatabaseKoinSingletons();

            // 5. Refresh cached Settings.Preference delegates to read the new channel's keys.
            refreshSettingsDelegates(settingsShared);

            // 6. Reload SongLikeState from the new channel's scoped preferences.
            reloadSongLikeState();

            // 7. Schedule download metadata sync into the newly active channel's database.
            DownloadMetadataSync.scheduleSyncToActive(
                    effectiveCtx,
                    ChannelIsolationManager.getActiveDatabaseName()
            );

            // 8. For the in-app channel switcher, schedule a live ViewModelStore clear +
            //    Activity.recreate() right after onNavigateBack() pops the LoginScreen.
            if (isSwitchingChannel) {
                scheduleLiveActivityReload(effectiveCtx);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed completing channel switch transition", t);
        }
    }

    private static void stopPlaybackAndService(Context context) {
        // Stop PlayerConnection via Koin if already instantiated.
        try {
            Map<?, ?> instances = getKoinInstancesMap();
            if (instances != null) {
                for (Object factory : instances.values()) {
                    Object value = readSingleFactoryValue(factory);
                    if (value != null && "com.metrolist.android.playback.PlayerConnection".equals(value.getClass().getName())) {
                        invokeNoArgMethod(value, "stop");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not invoke PlayerConnection.stop()", t);
        }

        // Stop MusicService so it releases the old MusicDatabase and clears notification/player state.
        try {
            Class<?> serviceClass = Class.forName("com.metrolist.android.playback.MusicService");
            context.stopService(new Intent(context, serviceClass));
        } catch (Throwable t) {
            Log.w(TAG, "Could not stop MusicService", t);
        }
    }

    private static void resetDatabaseKoinSingletons() {
        try {
            Map<?, ?> instances = getKoinInstancesMap();
            if (instances == null) {
                return;
            }
            Object oldDatabase = null;
            for (Object factory : instances.values()) {
                if (factory == null) {
                    continue;
                }
                Object value = readSingleFactoryValue(factory);
                if (value == null) {
                    continue;
                }
                String className = value.getClass().getName();
                if (shouldResetSingleton(value, className)) {
                    if (isMusicDatabase(value)) {
                        oldDatabase = value;
                    }
                    clearSingleFactoryValue(factory);
                }
            }
            if (oldDatabase != null) {
                try {
                    invokeNoArgMethod(oldDatabase, "close");
                    Log.i(TAG, "Closed previous MusicDatabase instance");
                } catch (Throwable t) {
                    Log.w(TAG, "Failed closing previous MusicDatabase", t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed resetting Koin database singletons", t);
        }
    }

    private static boolean shouldResetSingleton(Object value, String className) {
        if (KOIN_CLASSES_TO_RESET.contains(className)) {
            return true;
        }
        if (isMusicDatabase(value)) {
            return true;
        }
        // Catch anonymous/lambda implementations of LocalAudioSource or DAO wrappers.
        if (className.startsWith("com.metrolist.android.di.AppModuleKt$")) {
            return true;
        }
        Class<?>[] interfaces = value.getClass().getInterfaces();
        for (Class<?> iface : interfaces) {
            if ("com.metrolist.shared.db.daos.DatabaseDao".equals(iface.getName())
                    || "com.metrolist.shared.youtube.playback.LocalAudioSource".equals(iface.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMusicDatabase(Object value) {
        Class<?> c = value.getClass();
        while (c != null && c != Object.class) {
            if ("com.metrolist.shared.db.MusicDatabase".equals(c.getName())) {
                return true;
            }
            c = c.getSuperclass();
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> getKoinInstancesMap() {
        try {
            Class<?> globalContextClass = Class.forName("org.koin.core.context.GlobalContext");
            Object koin = null;
            // Try direct static field "_koin" first (survives R8 inlining of GlobalContext.get()).
            try {
                Field koinField = globalContextClass.getDeclaredField("_koin");
                koinField.setAccessible(true);
                koin = koinField.get(null);
            } catch (NoSuchFieldException ignored) {
            }
            // Fallback to GlobalContext.INSTANCE.get() / getOrNull() for unminified builds.
            if (koin == null) {
                Field instanceField = globalContextClass.getDeclaredField("INSTANCE");
                instanceField.setAccessible(true);
                Object instance = instanceField.get(null);
                if (instance != null) {
                    koin = invokeNoArgMethod(instance, "getOrNull");
                    if (koin == null) {
                        koin = invokeNoArgMethod(instance, "get");
                    }
                }
            }
            if (koin == null) {
                return null;
            }
            Field registryField = koin.getClass().getDeclaredField("instanceRegistry");
            registryField.setAccessible(true);
            Object registry = registryField.get(koin);
            if (registry == null) {
                return null;
            }
            Field instancesField = registry.getClass().getDeclaredField("_instances");
            instancesField.setAccessible(true);
            Object map = instancesField.get(registry);
            return (map instanceof Map) ? (Map<?, ?>) map : null;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to inspect Koin InstanceRegistry", t);
            return null;
        }
    }

    private static Object readSingleFactoryValue(Object factory) {
        if (factory == null) {
            return null;
        }
        if (!"org.koin.core.instance.SingleInstanceFactory".equals(factory.getClass().getName())) {
            return null;
        }
        try {
            Field valueField = factory.getClass().getDeclaredField("value");
            valueField.setAccessible(true);
            return valueField.get(factory);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void clearSingleFactoryValue(Object factory) {
        try {
            Field valueField = factory.getClass().getDeclaredField("value");
            valueField.setAccessible(true);
            valueField.set(factory, null);
        } catch (Throwable t) {
            Log.w(TAG, "Failed clearing Koin SingleInstanceFactory value", t);
        }
    }

    private static Object getSettingsSharedInstance() {
        try {
            Class<?> settingsClass = Class.forName("com.metrolist.shared.settings.Settings");
            // Check Lazy delegate "defaultShared$delegate" (present in R8 release APK).
            try {
                Field lazyField = settingsClass.getDeclaredField("defaultShared$delegate");
                lazyField.setAccessible(true);
                Object lazy = lazyField.get(null);
                if (lazy != null) {
                    return invokeNoArgMethod(lazy, "getValue");
                }
            } catch (NoSuchFieldException ignored) {
            }
            // Fallback to Companion.getShared().
            try {
                Field compField = settingsClass.getDeclaredField("Companion");
                compField.setAccessible(true);
                Object companion = compField.get(null);
                if (companion != null) {
                    return invokeNoArgMethod(companion, "getShared");
                }
            } catch (NoSuchFieldException ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to obtain Settings.shared", t);
        }
        return null;
    }

    private static void flushSettings(Object settingsShared) {
        if (settingsShared == null) {
            return;
        }
        try {
            invokeNoArgMethod(settingsShared, "flush");
        } catch (Throwable t) {
            Log.w(TAG, "Settings.flush() failed", t);
        }
    }

    private static void refreshSettingsDelegates(Object settingsShared) {
        if (settingsShared == null) {
            return;
        }
        try {
            Field mapField = settingsShared.getClass().getDeclaredField("preferenceRefreshers");
            mapField.setAccessible(true);
            Object mapObj = mapField.get(settingsShared);
            if (mapObj instanceof Map) {
                Map<?, ?> refreshers = (Map<?, ?>) mapObj;
                for (Map.Entry<?, ?> entry : refreshers.entrySet()) {
                    Object key = entry.getKey();
                    Object refresher = entry.getValue();
                    if (refresher != null && (key instanceof String)
                            && ChannelSettingsRouter.isIsolatedKey((String) key)) {
                        invokeNoArgMethod(refresher, "invoke");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed refreshing Settings preference delegates", t);
        }
    }

    private static void reloadSongLikeState() {
        try {
            Class<?> likeStateClass = Class.forName("com.metrolist.shared.state.SongLikeState");
            // First try SongLikeState.refreshFromSettings() if kept un-inlined.
            try {
                Method refresh = likeStateClass.getDeclaredMethod("refreshFromSettings");
                refresh.setAccessible(true);
                Field instanceField = likeStateClass.getDeclaredField("INSTANCE");
                instanceField.setAccessible(true);
                refresh.invoke(instanceField.get(null));
                return;
            } catch (NoSuchMethodException ignored) {
            }

            // R8 release path: clear caches and reload liked songs/recency from scoped Settings.
            clearStaticField(likeStateClass, "customOrdersSettings");
            clearStaticField(likeStateClass, "customOrdersCache");
            clearStaticField(likeStateClass, "successfulRefresh");

            try {
                Method setPreview = likeStateClass.getDeclaredMethod("setRemotePreview", Map.class);
                setPreview.setAccessible(true);
                setPreview.invoke(null, new Object[]{null});
            } catch (Throwable ignored) {
            }

            try {
                Method loadRecency = likeStateClass.getDeclaredMethod("loadLikedSongRecency");
                loadRecency.setAccessible(true);
                Object recencyList = loadRecency.invoke(null);
                Field recencyFlowField = likeStateClass.getDeclaredField("_likedSongRecency");
                recencyFlowField.setAccessible(true);
                Object recencyFlow = recencyFlowField.get(null);
                if (recencyFlow != null && recencyList != null) {
                    Method setValue = recencyFlow.getClass().getMethod("setValue", Object.class);
                    setValue.invoke(recencyFlow, recencyList);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not reload likedSongRecency", t);
            }

            try {
                Method loadSongs = likeStateClass.getDeclaredMethod("loadLikedSongs");
                loadSongs.setAccessible(true);
                Object songsList = loadSongs.invoke(null);
                if (songsList instanceof List) {
                    try {
                        Method updateDefault = likeStateClass.getDeclaredMethod("updateLikedSongs$default", List.class);
                        updateDefault.setAccessible(true);
                        updateDefault.invoke(null, songsList);
                    } catch (NoSuchMethodException e) {
                        Method update = likeStateClass.getDeclaredMethod("updateLikedSongs", List.class, Set.class);
                        update.setAccessible(true);
                        update.invoke(null, songsList, null);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not reload likedSongs", t);
            }

            try {
                Method refreshRemote = likeStateClass.getDeclaredMethod("refreshLikesFromRemoteAsync");
                refreshRemote.setAccessible(true);
                refreshRemote.invoke(null);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed reloading SongLikeState", t);
        }
    }

    private static void scheduleLiveActivityReload(Context context) {
        final Activity activity = unwrapActivity(context);
        if (activity == null) {
            Log.w(TAG, "No Activity available to recreate after channel switch");
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                try {
                    // Clear ViewModelStore before recreate() so Home, Library, Search, History,
                    // Stats, and Playback ViewModels are re-instantiated with the new channel's DB.
                    Object vmStore = invokeNoArgMethod(activity, "getViewModelStore");
                    if (vmStore != null) {
                        invokeNoArgMethod(vmStore, "clear");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Could not clear ViewModelStore before recreate", t);
                }
                try {
                    activity.recreate();
                } catch (Throwable t) {
                    Log.e(TAG, "Activity.recreate() failed after channel switch", t);
                }
            }
        });
    }

    private static Activity unwrapActivity(Context context) {
        Context current = context;
        int depth = 0;
        while (current instanceof ContextWrapper && depth < 16) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
            depth++;
        }
        return (current instanceof Activity) ? (Activity) current : null;
    }

    private static void clearStaticField(Class<?> clazz, String fieldName) {
        try {
            Field f = clazz.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(null, null);
        } catch (Throwable ignored) {
        }
    }

    private static Object invokeNoArgMethod(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass().getMethod(methodName);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (NoSuchMethodException e) {
            try {
                Method m = target.getClass().getDeclaredMethod(methodName);
                m.setAccessible(true);
                return m.invoke(target);
            } catch (Throwable ignored) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }
}
