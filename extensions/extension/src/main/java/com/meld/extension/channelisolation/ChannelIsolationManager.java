package com.meld.extension.channelisolation;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Manages persistent per-YouTube-channel identity mapping and Room database partitioning.
 *
 * <p>First-run data preservation: the first non-empty YouTube channel observed on an install is
 * permanently designated as the primary channel and maps to the original {@code song.db} database
 * and unscoped preference keys. Secondary channels receive isolated {@code song_<hash>.db} files
 * and namespaced preference keys.</p>
 */
@SuppressWarnings("unused")
public final class ChannelIsolationManager {
    private static final String TAG = "MeldChannelIsolation";
    private static final String PREFS_NAME = "meld_channel_isolation";
    private static final String KEY_PRIMARY_CHANNEL = "primary_channel_id";
    private static final String KEY_ACTIVE_CHANNEL = "active_channel_id";
    private static final String KEY_KNOWN_DATABASES = "known_databases";
    private static final String DEFAULT_DB_NAME = "song.db";
    private static final String DEFAULT_MELD_DB_NAME = "meld.db";

    private static final Object LOCK = new Object();

    private static volatile Context appContext;
    private static volatile String primaryChannelId;
    private static volatile String activeChannelId;
    private static volatile String pendingChannelId;
    private static volatile boolean initialized;

    private ChannelIsolationManager() {
    }

    /**
     * Initializes the manager from persisted SharedPreferences. Safe to invoke multiple times.
     */
    public static void init(Context context) {
        if (context == null) {
            return;
        }
        Context application = context.getApplicationContext();
        if (application == null) {
            application = context;
        }
        synchronized (LOCK) {
            if (appContext == null) {
                appContext = application;
            }
            if (!initialized) {
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                primaryChannelId = trimToNull(prefs.getString(KEY_PRIMARY_CHANNEL, null));
                activeChannelId = trimToNull(prefs.getString(KEY_ACTIVE_CHANNEL, null));
                initialized = true;
                Log.i(TAG, "Initialized: primary=" + mask(primaryChannelId)
                        + " active=" + mask(activeChannelId));
            }
        }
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
     * Mirrors Meld/Metrolist's {@code sanitizeDataSyncId}: trims whitespace and strips a trailing
     * {@code "||"} suffix when no user/page token follows it, while preserving {@code "<page>||<user>"}
     * for brand channels.
     */
    private static String sanitizeDataSyncId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.endsWith("||")) {
            trimmed = trimmed.substring(0, trimmed.length() - 2).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Called when AuthManager syncs a YouTube session to InnerTube.
     *
     * <p>On first startup, establishes the primary/active channel immediately so existing local
     * data in {@code song.db} stays bound to the current channel. When switching to a different
     * channel at runtime, stages the target channel as {@code pendingChannelId} until
     * {@link #commitPendingChannel()} completes the transition cleanly without letting upstream
     * login hooks overwrite the target channel's stored likes.</p>
     *
     * @return {@code true} if this session represents a switch to a different channel.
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
                return false;
            }
            if (activeChannelId == null) {
                activeChannelId = channelKey;
                pendingChannelId = null;
                persistChannelsLocked();
                return false;
            }
            if (channelKey.equals(activeChannelId)) {
                pendingChannelId = null;
                return false;
            }
            pendingChannelId = channelKey;
            Log.i(TAG, "Staged channel switch: " + mask(activeChannelId) + " -> " + mask(channelKey));
            return true;
        }
    }

    /**
     * Commits any staged channel switch so subsequent database and preference reads target the
     * newly selected channel.
     *
     * @return {@code true} if the active channel changed.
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

    /**
     * Clears any staged channel transition without switching (e.g. if login validation failed).
     */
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

    /**
     * Returns {@code true} when the active channel should use the default unscoped database
     * ({@code song.db}) and unscoped preference keys.
     */
    public static boolean isPrimaryChannel() {
        String active = activeChannelId;
        String primary = primaryChannelId;
        return active == null || primary == null || active.equals(primary);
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

    /**
     * Convenience overload used when the caller passes an {@code Object} context parameter
     * (matching {@code expect fun getDatabaseBuilder(context: Any?)}).
     */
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
