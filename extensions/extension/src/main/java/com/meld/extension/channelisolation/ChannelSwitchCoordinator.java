package com.meld.extension.channelisolation;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates the live channel-switching lifecycle in Meld and Metrolist:
 * <ol>
 *   <li>Detects channel switches when {@code AuthManager.syncToInnerTube} commits a new session.</li>
 *   <li>Stops active audio playback and clears/swaps the playback queue immediately.</li>
 *   <li>Cancels outgoing Spotify background scopes, detaches the import client, and clears
 *       Spotify-only WebView cookies so another channel can pair a different Spotify account.</li>
 *   <li>Commits the active channel boundary, flushes settings, and swaps both YouTube
 *       ({@code MusicDatabase}) and Meld Spotify ({@code MeldDatabase}) Koin singletons without
 *       closing in-use Room instances out from under in-flight background coroutines.</li>
 *   <li>Refreshes cached {@code Settings.Preference} delegates, reloads {@code SongLikeState},
 *       resets {@code HeldLikes} / {@code SpotifyLikedOrder}, and restarts Spotify background
 *       sync for the paired Spotify account.</li>
 *   <li>Clears the Activity's {@code ViewModelStore} and calls {@code Activity.recreate()} so Home,
 *       Library, Playlists, Search history, Listening history, and Spotify integration reload live
 *       without killing the app process.</li>
 * </ol>
 */
@SuppressWarnings("unused")
public final class ChannelSwitchCoordinator {
    private static final String TAG = "MeldChannelSwitch";

    private static final String[] SPOTIFY_WEB_PAGES = new String[]{
            "https://accounts.spotify.com/",
            "https://open.spotify.com/",
            "https://www.spotify.com/"
    };

    /**
     * Retains open Room database instances ({@code song*.db} and {@code meld*.db}) keyed by
     * database filename. Keeping previous channel databases open prevents
     * {@code IllegalStateException: Database is closed} in in-flight or cancelling Room coroutines
     * during live switches, and guarantees only one Room instance is ever created per file.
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
            "com.metrolist.shared.youtube.playback.LocalAudioSource",
            "com.meld.migration.LegacySpotifySongs"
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
            ChannelDebugLog.log("Coordinator", "onLoginFinalized skipped (no pending switch, isSwitching=" + isSwitchingChannel + ")");
            return;
        }

        try {
            ChannelDebugLog.log("Coordinator", "onLoginFinalized begin isSwitching=" + isSwitchingChannel
                    + " active=" + ChannelDebugLog.maskChannel(ChannelIsolationManager.getActiveChannelId()));
            // 1. Immediately stop active playback and clear/swap the playback queue.
            stopPlaybackAndService(effectiveCtx);

            // 2. Detach static Spotify vote listener & process-wide Spotify import client
            //    (without erasing the old channel's stored spotifySession).
            detachSpotifyGlobalState();

            // 3. Flush current settings so the old channel's YouTube & Spotify state is persisted.
            Object settingsShared = getSettingsSharedInstance();
            flushSettings(settingsShared);

            // 4. Record previous DB names, commit the new channel boundary, and resolve targets.
            String previousSongDb = ChannelIsolationManager.getActiveDatabaseName();
            String previousMeldDb = ChannelIsolationManager.getActiveMeldDatabaseName();
            ChannelIsolationManager.commitPendingChannel();
            String targetSongDb = ChannelIsolationManager.getActiveDatabaseName();
            String targetMeldDb = ChannelIsolationManager.getActiveMeldDatabaseName();
            ChannelDebugLog.log("Coordinator", "Committed channel="
                    + ChannelDebugLog.maskChannel(ChannelIsolationManager.getActiveChannelId())
                    + " songDb=" + previousSongDb + "->" + targetSongDb
                    + " meldDb=" + previousMeldDb + "->" + targetMeldDb);

            // 5. Swap Koin's YouTube + Spotify singletons without closing previous Room databases
            //    so in-flight/cancelling coroutines never throw "Database is closed".
            Object reusedSongDb = swapKoinSingletons(
                    previousSongDb,
                    targetSongDb,
                    previousMeldDb,
                    targetMeldDb
            );

            // 6. Rebind SongMetadataState to the target MusicDatabase (or clear until rebuilt).
            rebindSongMetadataState(reusedSongDb);

            // 7. Refresh cached Settings.Preference delegates (including all Spotify keys) so
            //    subsequent reads immediately reflect the newly active channel.
            refreshSettingsDelegates(settingsShared);

            // 8. Reset static HeldLikes / SpotifyLikedOrder caches, clear stale YouTubeSyncState
            //    failures, and reload SongLikeState bound to the newly active channel.
            resetSpotifyStaticCaches();
            clearYouTubeSyncFailures();
            reloadSongLikeState();

            // 9. Clear Spotify-only WebView cookies so connecting a Spotify account on another
            //    channel always prompts for that channel's Spotify login rather than auto-reusing
            //    the previous channel's WebView cookie (YouTube/Google cookies are untouched).
            clearSpotifyWebCookies();

            // 10. Restart Meld's eager Spotify background syncers (like sync & kept downloads)
            //     against the new channel's paired Spotify session and MeldDatabase.
            restartMeldSpotifyBackgroundServices();

            // 11. Schedule download metadata sync into the newly active channel's database.
            DownloadMetadataSync.scheduleSyncToActive(effectiveCtx, targetSongDb);

            // 12. For the in-app channel switcher, schedule a live ViewModelStore clear +
            //     Activity.recreate() right after onNavigateBack() pops the LoginScreen.
            if (isSwitchingChannel) {
                ChannelDebugLog.log("Coordinator", "Scheduling live Activity reload");
                scheduleLiveActivityReload(effectiveCtx);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed completing channel switch transition", t);
            ChannelDebugLog.log("Coordinator", "onLoginFinalized failed", t);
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
     * Retains the previous channel's {@code MusicDatabase} and {@code MeldDatabase} in
     * {@link #OPEN_DATABASES} (never closing them out from under running coroutines), restores
     * any previously opened instances for the target channel, cancels outgoing Spotify singleton
     * scopes, and resets all YouTube/Spotify dependent Koin singletons.
     */
    private static Object swapKoinSingletons(
            String previousSongDb,
            String targetSongDb,
            String previousMeldDb,
            String targetMeldDb
    ) {
        Object reusedSongDb = (targetSongDb != null) ? OPEN_DATABASES.get(targetSongDb) : null;
        Object reusedMeldDb = (targetMeldDb != null) ? OPEN_DATABASES.get(targetMeldDb) : null;
        try {
            Map<?, ?> instances = getKoinInstancesMap();
            if (instances == null) {
                return reusedSongDb;
            }
            for (Map.Entry<?, ?> entry : instances.entrySet()) {
                Object keyObj = entry.getKey();
                Object factory = entry.getValue();
                if (factory == null) {
                    continue;
                }
                String keyStr = (keyObj != null) ? keyObj.toString() : "";

                // Reset Meld's eager starter Jobs (meldLikeSyncStart, meldKeptDownloadsStart, etc.).
                if (isMeldEagerStarterKey(keyStr)) {
                    Object job = readSingleFactoryValue(factory);
                    if (job != null) {
                        cancelJob(job);
                        setSingleFactoryValue(factory, null);
                    }
                    continue;
                }

                Object value = readSingleFactoryValue(factory);
                if (value == null) {
                    continue;
                }
                String className = value.getClass().getName();

                if (isMusicDatabase(value)) {
                    if (previousSongDb != null) {
                        OPEN_DATABASES.put(previousSongDb, value);
                    }
                    setSingleFactoryValue(factory, reusedSongDb);
                } else if (isMeldDatabase(value)) {
                    if (previousMeldDb != null) {
                        OPEN_DATABASES.put(previousMeldDb, value);
                    }
                    setSingleFactoryValue(factory, reusedMeldDb);
                } else if (shouldResetSingleton(value, className)) {
                    // Cancel outgoing Spotify coroutine scopes so old-account pollers/syncers stop.
                    if (className.startsWith("com.meld.spotify.") || className.startsWith("com.meld.migration.")) {
                        cancelSingletonScopeIfPresent(value);
                    }
                    setSingleFactoryValue(factory, null);
                }
            }
            Log.i(TAG, "Swapped Koin singletons: song=" + previousSongDb + "->" + targetSongDb
                    + " (reused=" + (reusedSongDb != null) + "), meld=" + previousMeldDb + "->" + targetMeldDb
                    + " (reused=" + (reusedMeldDb != null) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed swapping Koin singletons", t);
        }
        return reusedSongDb;
    }

    private static boolean isMeldEagerStarterKey(String key) {
        return key.contains("meldLikeSyncStart")
                || key.contains("meldKeptDownloadsStart")
                || key.contains("meldManualMatchesStart")
                || key.contains("meldLegacySessionStart")
                || key.contains("meldQueueResumeStart");
    }

    /**
     * Re-queues {@code meldLikeSyncStart} and {@code meldKeptDownloadsStart} into Koin's
     * {@code eagerInstances} and calls {@code Koin.createEagerInstances()} so background Spotify
     * like sync and kept-downloads sync start immediately for the newly active channel's Spotify
     * account.
     */
    @SuppressWarnings("unchecked")
    private static void restartMeldSpotifyBackgroundServices() {
        try {
            Object koin = getKoinInstance();
            if (koin == null) {
                return;
            }
            Field registryField = koin.getClass().getDeclaredField("instanceRegistry");
            registryField.setAccessible(true);
            Object registry = registryField.get(koin);
            if (registry == null) {
                return;
            }
            Field instancesField = registry.getClass().getDeclaredField("_instances");
            instancesField.setAccessible(true);
            Object instancesObj = instancesField.get(registry);
            Field eagerField = registry.getClass().getDeclaredField("eagerInstances");
            eagerField.setAccessible(true);
            Object eagerObj = eagerField.get(registry);
            if (!(instancesObj instanceof Map) || !(eagerObj instanceof Map)) {
                return;
            }

            Map<?, ?> instances = (Map<?, ?>) instancesObj;
            Map<Object, Object> eager = (Map<Object, Object>) eagerObj;
            List<Object> toRestart = new ArrayList<>();
            for (Map.Entry<?, ?> entry : instances.entrySet()) {
                String keyStr = (entry.getKey() != null) ? entry.getKey().toString() : "";
                if (keyStr.contains("meldLikeSyncStart") || keyStr.contains("meldKeptDownloadsStart")) {
                    Object factory = entry.getValue();
                    if (factory != null) {
                        setSingleFactoryValue(factory, null);
                        toRestart.add(factory);
                    }
                }
            }
            if (!toRestart.isEmpty()) {
                for (Object factory : toRestart) {
                    eager.put(factory.hashCode(), factory);
                }
                invokeNoArgMethod(koin, "createEagerInstances");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not restart Meld Spotify background services", t);
        }
    }

    /**
     * Clears {@code LocalVotes.listener} and detaches the cached HTTP client in
     * {@code androidSpotifyImportManager} without erasing the stored {@code spotifySession}.
     */
    private static void detachSpotifyGlobalState() {
        // 1. Clear LocalVotes.listener so votes don't go to the outgoing SpotifyLikeSync.
        try {
            Class<?> localVotesClass = Class.forName("com.meld.spotify.likes.LocalVotes");
            clearStaticField(localVotesClass, "listener");
        } catch (ClassNotFoundException ignored) {
            // Upstream Metrolist does not have Meld Spotify classes.
        } catch (Throwable t) {
            Log.w(TAG, "Could not clear LocalVotes.listener", t);
        }

        // 2. Detach androidSpotifyImportManager's cached SpotifyClient without calling logout()
        //    (logout() would overwrite Settings.shared.spotifySession with "").
        try {
            Class<?> holderClass = Class.forName("com.metrolist.android.spotifyimport.AndroidSpotifyImportManagerKt");
            Field lazyField = holderClass.getDeclaredField("androidSpotifyImportManager$delegate");
            lazyField.setAccessible(true);
            Object lazy = lazyField.get(null);
            if (lazy != null) {
                Object isInit = invokeNoArgMethod(lazy, "isInitialized");
                if (Boolean.TRUE.equals(isInit)) {
                    Object manager = invokeNoArgMethod(lazy, "getValue");
                    if (manager != null) {
                        Object previousClient = null;
                        synchronized (manager) {
                            try {
                                Field genField = manager.getClass().getDeclaredField("sessionGeneration");
                                genField.setAccessible(true);
                                genField.setLong(manager, genField.getLong(manager) + 1L);
                            } catch (Throwable ignored) {
                            }
                            Field clientField = manager.getClass().getDeclaredField("client");
                            clientField.setAccessible(true);
                            previousClient = clientField.get(manager);
                            clientField.set(manager, null);
                        }
                        if (previousClient != null) {
                            invokeNoArgMethod(previousClient, "close");
                        }
                    }
                }
            }
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Could not detach androidSpotifyImportManager client", t);
        }
    }

    /**
     * Resets static in-memory Spotify caches ({@code HeldLikes} and {@code SpotifyLikedOrder})
     * so they immediately reload from the newly active channel's scoped preferences/database.
     */
    private static void resetSpotifyStaticCaches() {
        // Reset HeldLikes cache so HeldLikes.current() reloads meldHeldLikesJson for the new channel.
        try {
            Class<?> heldLikesClass = Class.forName("com.meld.spotify.likes.HeldLikes");
            clearStaticField(heldLikesClass, "loadedFrom");
            Field heldStateField = heldLikesClass.getDeclaredField("held$delegate");
            heldStateField.setAccessible(true);
            Object stateObj = heldStateField.get(null);
            if (stateObj != null) {
                Method setValue = stateObj.getClass().getMethod("setValue", Object.class);
                setValue.invoke(stateObj, Collections.emptyMap());
            }
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Could not reset HeldLikes", t);
        }

        // Reset SpotifyLikedOrder to an empty SpotifyLikeOrderData until the new channel's sync publishes.
        try {
            Class<?> orderClass = Class.forName("com.meld.spotify.likes.SpotifyLikedOrder");
            Class<?> dataClass = Class.forName("com.meld.spotify.likes.SpotifyLikeOrderData");
            clearStaticField(orderClass, "last");
            Constructor<?> emptyCtor = dataClass.getDeclaredConstructor();
            emptyCtor.setAccessible(true);
            Object emptyData = emptyCtor.newInstance();
            Field dataStateField = orderClass.getDeclaredField("data$delegate");
            dataStateField.setAccessible(true);
            Object stateObj = dataStateField.get(null);
            if (stateObj != null) {
                Method setValue = stateObj.getClass().getMethod("setValue", Object.class);
                setValue.invoke(stateObj, emptyData);
            }
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Could not reset SpotifyLikedOrder", t);
        }
    }

    /**
     * Clears only Spotify's WebView cookies (leaving Google/YouTube cookies untouched), matching
     * Meld's {@code forgetSpotifyWebSession()} so pairing a different Spotify account on another
     * channel presents a clean Spotify login page.
     */
    private static void clearSpotifyWebCookies() {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    CookieManager cookies = CookieManager.getInstance();
                    if (cookies == null) {
                        return;
                    }
                    for (String page : SPOTIFY_WEB_PAGES) {
                        String raw = cookies.getCookie(page);
                        if (raw == null || raw.isEmpty()) {
                            continue;
                        }
                        String[] parts = raw.split(";");
                        for (String part : parts) {
                            int eq = part.indexOf('=');
                            String name = (eq >= 0 ? part.substring(0, eq) : part).trim();
                            if (!name.isEmpty()) {
                                cookies.setCookie(page, name + "=; Max-Age=0; Path=/; Domain=.spotify.com; Secure");
                                cookies.setCookie(page, name + "=; Max-Age=0; Path=/; Secure");
                            }
                        }
                    }
                    cookies.flush();
                } catch (Throwable t) {
                    Log.w(TAG, "Could not clear Spotify WebView cookies", t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            new Handler(Looper.getMainLooper()).post(task);
        }
    }

    private static void cancelSingletonScopeIfPresent(Object singleton) {
        if (singleton == null) {
            return;
        }
        try {
            Field scopeField = singleton.getClass().getDeclaredField("scope");
            scopeField.setAccessible(true);
            Object scope = scopeField.get(singleton);
            if (scope != null) {
                cancelCoroutineScope(scope);
            }
        } catch (NoSuchFieldException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Could not cancel scope for " + singleton.getClass().getSimpleName(), t);
        }
    }

    private static void cancelCoroutineScope(Object scope) {
        try {
            Object ctx = invokeNoArgMethod(scope, "getCoroutineContext");
            if (ctx == null) {
                return;
            }
            Class<?> jobKeyClass = Class.forName("kotlinx.coroutines.Job$Key");
            Field keyInstanceField = jobKeyClass.getDeclaredField("$$INSTANCE");
            keyInstanceField.setAccessible(true);
            Object jobKey = keyInstanceField.get(null);
            if (jobKey == null) {
                return;
            }
            Class<?> ctxKeyIface = Class.forName("kotlin.coroutines.CoroutineContext$Key");
            Method getMethod = ctx.getClass().getMethod("get", ctxKeyIface);
            Object job = getMethod.invoke(ctx, jobKey);
            if (job != null) {
                cancelJob(job);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not cancel CoroutineScope", t);
        }
    }

    private static void cancelJob(Object job) {
        if (job == null) {
            return;
        }
        try {
            Method cancel = job.getClass().getMethod("cancel", CancellationException.class);
            cancel.invoke(job, new Object[]{null});
        } catch (Throwable ignored) {
        }
    }

    /**
     * Updates {@code SongMetadataState.boundDatabase} so playback-derived metadata flows
     * immediately switch to the new channel's database. Because the previous {@code MusicDatabase}
     * remains open in {@link #OPEN_DATABASES}, cancelling or finishing in-flight queries never throws.
     */
    private static void rebindSongMetadataState(Object newDatabase) {
        try {
            Class<?> stateClass = Class.forName("com.metrolist.shared.state.SongMetadataState");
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
        if (isMusicDatabase(value) || isMeldDatabase(value)) {
            return true;
        }
        // Reset all Meld Spotify and Meld DB DAO singletons so the paired Spotify account switches.
        if (className.startsWith("com.meld.spotify.") || className.startsWith("com.meld.db.")) {
            return true;
        }
        // Catch anonymous/lambda implementations of LocalAudioSource or DAO wrappers.
        if (className.startsWith("com.metrolist.android.di.AppModuleKt$")) {
            return true;
        }
        Class<?>[] interfaces = value.getClass().getInterfaces();
        for (Class<?> iface : interfaces) {
            String ifaceName = iface.getName();
            if ("com.metrolist.shared.db.daos.DatabaseDao".equals(ifaceName)
                    || "com.metrolist.shared.youtube.playback.LocalAudioSource".equals(ifaceName)
                    || ifaceName.startsWith("com.meld.spotify.")
                    || ifaceName.startsWith("com.meld.db.")) {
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

    private static boolean isMeldDatabase(Object value) {
        Class<?> c = value.getClass();
        while (c != null && c != Object.class) {
            if ("com.meld.db.MeldDatabase".equals(c.getName())) {
                return true;
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private static Object getKoinInstance() {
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
            return koin;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to obtain Koin GlobalContext", t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> getKoinInstancesMap() {
        try {
            Object koin = getKoinInstance();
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

    static Object getSettingsSharedInstance() {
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

    private static void clearYouTubeSyncFailures() {
        try {
            Class<?> syncClass = Class.forName("com.metrolist.shared.auth.YouTubeSyncState");
            Field pendingField = syncClass.getDeclaredField("pending");
            pendingField.setAccessible(true);
            Object flow = pendingField.get(null);
            if (flow != null) {
                Method setValue = flow.getClass().getMethod("setValue", Object.class);
                setValue.invoke(flow, Collections.emptyMap());
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not clear YouTubeSyncState failures", t);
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

            // Re-bind SongLikeState's orderAccount to the newly committed channel's scoped preference
            // before starting a remote likes refresh.
            try {
                Method activate = likeStateClass.getDeclaredMethod("activateCurrentAccount");
                activate.setAccessible(true);
                activate.invoke(null);
            } catch (Throwable ignored) {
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

    static void scheduleLiveActivityReload(Context context) {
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
