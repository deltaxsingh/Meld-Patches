package com.meld.extension.channelisolation;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Manages persistent per-YouTube-channel identity mapping, Room database partitioning,
 * cached channel metadata, and live foreground Activity tracking.
 *
 * <p>First-run data preservation: the first non-empty YouTube channel observed on an install is
 * permanently designated as the primary channel and maps to the original {@code song.db} /
 * {@code meld.db} databases and unscoped preference keys. Secondary channels receive isolated
 * {@code song_<hash>.db} / {@code meld_<hash>.db} files and namespaced preference keys.</p>
 */
@SuppressWarnings("unused")
public final class ChannelIsolationManager {
    private static final String TAG = "MeldChannelIsolation";
    private static final String PREFS_NAME = "meld_channel_isolation";
    private static final String KEY_PRIMARY_CHANNEL = "primary_channel_id";
    private static final String KEY_ACTIVE_CHANNEL = "active_channel_id";
    private static final String KEY_KNOWN_DATABASES = "known_databases";
    private static final String KEY_CACHED_CHANNELS = "cached_channels_json";
    private static final String DEFAULT_DB_NAME = "song.db";
    private static final String DEFAULT_MELD_DB_NAME = "meld.db";

    private static final Object LOCK = new Object();

    private static volatile Context appContext;
    private static volatile WeakReference<Activity> currentActivityRef;
    private static volatile boolean lifecycleRegistered;
    private static volatile String primaryChannelId;
    private static volatile String activeChannelId;
    private static volatile String pendingChannelId;
    private static volatile boolean initialized;

    private ChannelIsolationManager() {
    }

    /**
     * Initializes the manager from persisted SharedPreferences and registers Activity tracking.
     * Safe to invoke multiple times.
     */
    public static void init(Context context) {
        if (context == null) {
            return;
        }
        if (context instanceof Activity) {
            currentActivityRef = new WeakReference<>((Activity) context);
        }
        Context application = context.getApplicationContext();
        if (application == null) {
            application = context;
        }
        synchronized (LOCK) {
            if (appContext == null) {
                appContext = application;
            }
            if (!lifecycleRegistered && application instanceof Application) {
                registerActivityTracker((Application) application);
                lifecycleRegistered = true;
            }
            if (!initialized) {
                ChannelDebugLog.init(appContext);
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                primaryChannelId = trimToNull(prefs.getString(KEY_PRIMARY_CHANNEL, null));
                activeChannelId = trimToNull(prefs.getString(KEY_ACTIVE_CHANNEL, null));
                initialized = true;
                String msg = "Initialized: primary=" + mask(primaryChannelId)
                        + " active=" + mask(activeChannelId)
                        + " songDb=" + computeDatabaseNameLocked(DEFAULT_DB_NAME)
                        + " meldDb=" + computeMeldDatabaseNameLocked(DEFAULT_MELD_DB_NAME);
                Log.i(TAG, msg);
                ChannelDebugLog.log("Manager", msg);
            }
        }
    }

    private static void registerActivityTracker(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                currentActivityRef = new WeakReference<>(activity);
            }

            @Override
            public void onActivityStarted(Activity activity) {
                currentActivityRef = new WeakReference<>(activity);
            }

            @Override
            public void onActivityResumed(Activity activity) {
                currentActivityRef = new WeakReference<>(activity);
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                WeakReference<Activity> ref = currentActivityRef;
                if (ref != null && ref.get() == activity) {
                    currentActivityRef = null;
                }
            }
        });
    }

    public static Activity getCurrentActivity() {
        WeakReference<Activity> ref = currentActivityRef;
        if (ref == null) {
            return null;
        }
        Activity activity = ref.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity;
    }

    public static Context getAppContext() {
        return appContext;
    }

    /**
     * Produces a canonical, stable channel key from YouTube's dataSyncId and authUser index.
     * Returns {@code null} if no identifiable channel session is active (e.g. signed out).
     */
    public static String normalizeChannelId(String dataSyncId, String authUser) {
        String sanitized = sanitizeDataSyncId(dataSyncId);
        if (sanitized == null) {
            return null;
        }
        String user = trimToNull(authUser);
        if (user == null) {
            user = "0";
        }
        return sanitized + "|" + user;
    }

    /**
     * Mirrors Meld/Metrolist's {@code TokenLoginScreenKt.sanitizeDataSyncId}:
     * trims whitespace, takes the segment before {@code "||"} when non-blank (e.g. brand channel
     * {@code "<pageId>||<userId>"} -> {@code "<pageId>"}), or falls back to the segment after
     * {@code "||"} when the prefix is blank (e.g. {@code "||<userId>"} -> {@code "<userId>"}).
     */
    public static String sanitizeDataSyncId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int sep = trimmed.indexOf("||");
        if (sep >= 0) {
            String before = trimmed.substring(0, sep).trim();
            if (!before.isEmpty()) {
                return before;
            }
            String after = trimmed.substring(sep + 2).trim();
            return after.isEmpty() ? null : after;
        }
        return trimmed;
    }

    /**
     * Called when AuthManager syncs a YouTube session to InnerTube.
     */
    public static boolean onSessionSynced(String dataSyncId, String authUser) {
        String channelKey = normalizeChannelId(dataSyncId, authUser);
        if (channelKey == null) {
            return false;
        }
        synchronized (LOCK) {
            if (primaryChannelId == null) {
                primaryChannelId = channelKey;
                activeChannelId = channelKey;
                pendingChannelId = null;
                persistChannelsLocked();
                recordDatabaseNameLocked(DEFAULT_DB_NAME);
                Log.i(TAG, "Bound existing primary channel: " + mask(channelKey));
                ChannelDebugLog.log("Manager", "Bound primary channel=" + mask(channelKey));
                return false;
            }
            if (activeChannelId == null) {
                activeChannelId = channelKey;
                pendingChannelId = null;
                persistChannelsLocked();
                ChannelDebugLog.log("Manager", "Set initial active channel=" + mask(channelKey));
                return false;
            }
            if (channelKey.equals(activeChannelId)) {
                pendingChannelId = null;
                return false;
            }
            pendingChannelId = channelKey;
            Log.i(TAG, "Staged channel switch: " + mask(activeChannelId) + " -> " + mask(channelKey));
            ChannelDebugLog.log("Manager", "Staged switch: " + mask(activeChannelId) + " -> " + mask(channelKey));
            return true;
        }
    }

    /**
     * Commits any staged channel switch so subsequent database and preference reads target the
     * newly selected channel.
     */
    public static boolean commitPendingChannel() {
        synchronized (LOCK) {
            if (pendingChannelId == null || pendingChannelId.equals(activeChannelId)) {
                pendingChannelId = null;
                return false;
            }
            String previous = activeChannelId;
            activeChannelId = pendingChannelId;
            pendingChannelId = null;
            if (primaryChannelId == null) {
                primaryChannelId = activeChannelId;
            }
            persistChannelsLocked();
            String activeDb = computeDatabaseNameLocked(DEFAULT_DB_NAME);
            recordDatabaseNameLocked(activeDb);
            Log.i(TAG, "Committed channel switch: " + mask(previous) + " -> " + mask(activeChannelId)
                    + " (db=" + activeDb + ")");
            return true;
        }
    }

    public static void clearPendingChannel() {
        synchronized (LOCK) {
            pendingChannelId = null;
        }
    }

    public static boolean hasPendingChannelSwitch() {
        synchronized (LOCK) {
            return pendingChannelId != null && !pendingChannelId.equals(activeChannelId);
        }
    }

    public static String getPrimaryChannelId() {
        return primaryChannelId;
    }

    public static String getActiveChannelId() {
        return activeChannelId;
    }

    /**
     * Returns {@code true} when the active channel should use the default unscoped database
     * ({@code song.db} / {@code meld.db}) and unscoped preference keys.
     */
    public static boolean isPrimaryChannel() {
        String active = activeChannelId;
        String primary = primaryChannelId;
        return active == null || primary == null || active.equals(primary);
    }

    /**
     * Returns whether an arbitrary canonical channel key maps to the primary (unscoped) slot.
     */
    public static boolean isPrimaryChannelKey(String channelKey) {
        String primary = primaryChannelId;
        if (channelKey == null || channelKey.isEmpty()) {
            return true;
        }
        return primary == null || channelKey.equals(primary);
    }

    /**
     * Returns a filesystem-safe 16-character hex hash for the active secondary channel, or
     * {@code null} when on the primary channel.
     */
    public static String getActiveChannelHash() {
        if (isPrimaryChannel()) {
            return null;
        }
        return hashChannelKey(activeChannelId);
    }

    /**
     * Computes the exact preference storage key for {@code baseKey} under a specific
     * {@code channelKey} (unscoped for the primary channel, suffixed with {@code __ch_<hash>} for
     * secondary channels).
     */
    public static String getScopedKeyForChannel(String baseKey, String channelKey) {
        if (baseKey == null || isPrimaryChannelKey(channelKey)) {
            return baseKey;
        }
        return baseKey + "__ch_" + hashChannelKey(channelKey);
    }

    /**
     * Resolves the Room database filename for the currently active channel.
     *
     * <p>Handles both {@code song.db} (YouTube/Metrolist library) and {@code meld.db}
     * (Meld Spotify integration database), keeping the primary channel bound to the original
     * filenames so existing user data is preserved.</p>
     */
    public static String resolveDatabaseName(Context context, String defaultName) {
        if (context != null) {
            init(context);
        }
        if (defaultName == null) {
            return null;
        }
        if (DEFAULT_DB_NAME.equals(defaultName)) {
            synchronized (LOCK) {
                String resolved = computeDatabaseNameLocked(defaultName);
                recordDatabaseNameLocked(resolved);
                return resolved;
            }
        }
        if (DEFAULT_MELD_DB_NAME.equals(defaultName)) {
            synchronized (LOCK) {
                return computeMeldDatabaseNameLocked(defaultName);
            }
        }
        return defaultName;
    }

    public static String resolveDatabaseNameFromObject(Object contextObj, String defaultName) {
        Context ctx = (contextObj instanceof Context) ? (Context) contextObj : appContext;
        return resolveDatabaseName(ctx, defaultName);
    }

    public static String getActiveDatabaseName() {
        synchronized (LOCK) {
            return computeDatabaseNameLocked(DEFAULT_DB_NAME);
        }
    }

    public static String getActiveMeldDatabaseName() {
        synchronized (LOCK) {
            return computeMeldDatabaseNameLocked(DEFAULT_MELD_DB_NAME);
        }
    }

    public static Set<String> getKnownDatabaseNames(Context context) {
        if (context != null) {
            init(context);
        }
        synchronized (LOCK) {
            Set<String> result = new HashSet<>();
            result.add(DEFAULT_DB_NAME);
            if (appContext != null) {
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                Set<String> stored = prefs.getStringSet(KEY_KNOWN_DATABASES, null);
                if (stored != null) {
                    result.addAll(stored);
                }
            }
            result.add(computeDatabaseNameLocked(DEFAULT_DB_NAME));
            return Collections.unmodifiableSet(result);
        }
    }

    public static String loadCachedChannelsJson() {
        Context ctx = appContext;
        if (ctx == null) {
            return null;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_CACHED_CHANNELS, null);
    }

    public static void saveCachedChannelsJson(String json) {
        Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (json == null || json.isEmpty()) {
            prefs.edit().remove(KEY_CACHED_CHANNELS).apply();
        } else {
            prefs.edit().putString(KEY_CACHED_CHANNELS, json).apply();
        }
    }

    private static String computeDatabaseNameLocked(String defaultName) {
        if (isPrimaryChannel()) {
            return defaultName;
        }
        return "song_" + hashChannelKey(activeChannelId) + ".db";
    }

    private static String computeMeldDatabaseNameLocked(String defaultName) {
        if (isPrimaryChannel()) {
            return defaultName;
        }
        return "meld_" + hashChannelKey(activeChannelId) + ".db";
    }

    private static void persistChannelsLocked() {
        if (appContext == null) {
            return;
        }
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        if (primaryChannelId != null) {
            editor.putString(KEY_PRIMARY_CHANNEL, primaryChannelId);
        }
        if (activeChannelId != null) {
            editor.putString(KEY_ACTIVE_CHANNEL, activeChannelId);
        }
        editor.commit();
    }

    private static void recordDatabaseNameLocked(String dbName) {
        if (appContext == null || dbName == null || dbName.isEmpty()) {
            return;
        }
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> existing = prefs.getStringSet(KEY_KNOWN_DATABASES, null);
        if (existing != null && existing.contains(dbName)) {
            return;
        }
        Set<String> updated = new HashSet<>();
        if (existing != null) {
            updated.addAll(existing);
        }
        updated.add(DEFAULT_DB_NAME);
        updated.add(dbName);
        prefs.edit().putStringSet(KEY_KNOWN_DATABASES, updated).apply();
    }

    static String hashChannelKey(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < bytes.length; i++) {
                int v = bytes[i] & 0xFF;
                if (v < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String mask(String value) {
        if (value == null) {
            return "null";
        }
        return "ch#" + hashChannelKey(value).substring(0, 8);
    }
}
