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
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates the live channel-switching lifecycle in Meld and Metrolist:
 * <ol>
 *   <li>Detects channel switches when {@code AuthManager.syncToInnerTube} commits a new session.</li>
 *   <li>Stops active audio playback and clears/swaps the playback queue immediately.</li>
 *   <li>Commits the active channel boundary, flushes settings, and swaps database-backed Koin
 *       singletons to the target channel's database without closing in-use Room instances out from
 *       under in-flight background coroutines.</li>
 *   <li>Rebinds long-lived state holders ({@code SongMetadataState}, {@code SongLikeState}) and
 *       refreshes cached {@code Settings.Preference} delegates.</li>
 *   <li>Clears the Activity's {@code ViewModelStore} and calls {@code Activity.recreate()} so Home,
 *       Library, Playlists, Search history, and Listening history reload live without killing the
 *       app process.</li>
 * </ol>
 */
@SuppressWarnings("unused")
public final class ChannelSwitchCoordinator {
    private static final String TAG = "MeldChannelSwitch";

    /**
     * Retains open Room {@code MusicDatabase} instances keyed by database filename (e.g.
     * {@code song.db}, {@code song_<hash>.db}). Keeping previous channel databases open prevents
     * {@code IllegalStateException: Database is closed} in in-flight or cancelling Room coroutines
     * (such as {@code SongMetadataState}, {@code PendingPlaylistAdds}, or ViewModels) during live
     * switches, and ensures only one Room instance is ever created per database file when
     * switching back and forth between channels.
     */
    private static final ConcurrentHashMap<String, Object> OPEN_DATABASES = new ConcurrentHashMap<>();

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
     * Hooked into {@code AudioCacheManager.<init>(Context, MusicDatabase)} whenever Koin creates
     * a channel's cache manager and database. Registers the open {@code MusicDatabase} instance,
     * rebinds {@code SongMetadataState} to it, and triggers global download metadata sync.
     */
    public static void onDatabaseReady(Context context, Object database) {
        if (context != null) {
            ChannelIsolationManager.init(context);
        }
        String activeDbName = ChannelIsolationManager.getActiveDatabaseName();
        if (database != null && activeDbName != null) {
            OPEN_DATABASES.put(activeDbName, database);
            rebindSongMetadataState(database);
        }
        if (context != null) {
            DownloadMetadataSync.onAudioCacheManagerCreated(context);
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

            // 3. Record previous DB name, commit the new channel boundary, and resolve target DB name.
            String previousDbName = ChannelIsolationManager.getActiveDatabaseName();
            ChannelIsolationManager.commitPendingChannel();
            String targetDbName = ChannelIsolationManager.getActiveDatabaseName();

            // 4. Swap Koin's database-backed singletons without closing the previous MusicDatabase
            //    so in-flight/cancelling Room coroutines never throw "Database is closed".
            Object reusedTargetDb = swapDatabaseKoinSingletons(previousDbName, targetDbName);

            // 5. Rebind SongMetadataState (if we already have an open DB for targetDbName, switch
            //    to it now; otherwise onDatabaseReady() will rebind as soon as Koin builds it).
            rebindSongMetadataState(reusedTargetDb);

            // 6. Refresh cached Settings.Preference delegates to read the new channel's keys.
            refreshSettingsDelegates(settingsShared);

            // 7. Reload SongLikeState from the new channel's scoped preferences.
            reloadSongLikeState();

            // 8. Schedule download metadata sync into the newly active channel's database.
            DownloadMetadataSync.scheduleSyncToActive(effectiveCtx, targetDbName);

            // 9. For the in-app channel switcher, schedule a live ViewModelStore clear +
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

    /**
     * Retains the previous channel's {@code MusicDatabase} in {@link #OPEN_DATABASES} (never
     * closing it out from under running coroutines), restores any previously opened instance for
     * {@code targetDbName} into Koin's {@code MusicDatabase} factory (or clears it to {@code null}
     * so Koin builds a fresh instance on next access), and resets all dependent Koin singletons.
     */
    private static Object swapDatabaseKoinSingletons(String previousDbName, String targetDbName) {
        Object reusedTargetDb = (targetDbName != null) ? OPEN_DATABASES.get(targetDbName) : null;
        try {
            Map<?, ?> instances = getKoinInstancesMap();
            if (instances == null) {
                return reusedTargetDb;
            }
            for (Object factory : instances.values()) {
                if (factory == null) {
                    continue;
                }
                Object value = readSingleFactoryValue(factory);
                if (value == null) {
                    continue;
                }
                String className = value.getClass().getName();
                if (isMusicDatabase(value)) {
                    if (previousDbName != null) {
                        OPEN_DATABASES.put(previousDbName, value);
                    }
                    // Reuse existing open DB for target channel if already created; otherwise null
                    // so Koin lazily builds it via getDatabaseBuilder() for targetDbName.
                    setSingleFactoryValue(factory, reusedTargetDb);
                } else if (shouldResetSingleton(value, className)) {
                    setSingleFactoryValue(factory, null);
                }
            }
            Log.i(TAG, "Swapped Koin DB singletons: " + previousDbName + " -> " + targetDbName
                    + " (reused=" + (reusedTargetDb != null) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed swapping Koin database singletons", t);
        }
        return reusedTargetDb;
    }

    /**
     * Updates {@code SongMetadataState.boundDatabase} and cancels any previous metadata collector
     * job gracefully. Because the previous {@code MusicDatabase} remains open in
     * {@link #OPEN_DATABASES}, cancelling or finishing in-flight queries never throws.
     */
    private static void rebindSongMetadataState(Object newDatabase) {
        try {
            Class<?> stateClass = Class.forName("com.metrolist.shared.state.SongMetadataState");
            // Check if already bound to this exact instance.
            if (newDatabase != null) {
                try {
                    Field dbField = stateClass.getDeclaredField("database");
                    dbField.setAccessible(true);
                    if (dbField.get(null) == newDatabase) {
                        return;
                    }
                    dbField.set(null, newDatabase);
                } catch (Throwable ignored) {
                }
            }

            // Update boundDatabase StateFlow so playbackChanges/transformLatest flows immediately
            // switch to the new channel's database (or idle cleanly if null until Koin creates it).
            try {
                Field boundField = stateClass.getDeclaredField("boundDatabase");
                boundField.setAccessible(true);
                Object boundFlow = boundField.get(null);
                if (boundFlow != null) {
                    Method setValue = boundFlow.getClass().getMethod("setValue", Object.class);
                    setValue.invoke(boundFlow, newDatabase);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not update SongMetadataState.boundDatabase", t);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not rebind SongMetadataState", t);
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

    private static void setSingleFactoryValue(Object factory, Object newValue) {
        try {
            Field valueField = factory.getClass().getDeclaredField("value");
            valueField.setAccessible(true);
            valueField.set(factory, newValue);
        } catch (Throwable t) {
            Log.w(TAG, "Failed updating Koin SingleInstanceFactory value", t);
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
