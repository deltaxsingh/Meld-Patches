package com.meld.extension.channelisolation;

import android.util.AtomicFile;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Routes per-channel preference keys (search history, favorites/liked songs, persisted playback
 * queue, and home/library snapshots) to channel-scoped keys while leaving all global app settings
 * (theme, audio quality, lyrics, scrobbling, downloads/cache config, etc.) untouched.
 */
@SuppressWarnings("unused")
public final class ChannelSettingsRouter {
    private static final String TAG = "MeldChannelSettings";

    private static final Set<String> ISOLATED_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // Search history & recent played search items
            "searchHistory",
            "recentPlayedSearchSongsJson",
            // Favorites / liked & disliked songs and custom ordering
            "likedSongsJson",
            "likedSongsRecencyJson",
            "likedSongIds",
            "dislikedSongIds",
            "likedSongsOrderCustomized",
            "likedSongsOrderAccount",
            "likedSongsCustomOrdersJson",
            // Active & persisted playback queue state
            "persistentPlaybackState",
            "persistentPlaybackPosition",
            "pendingContinuePlayback",
            // Feed & library cache snapshots
            "lastHomePageJson",
            "lastLibraryRefreshEpoch",
            "lastLibraryRefreshAccount",
            // Meld Spotify account pairing & per-account sync/library/queue state
            "spotifySession",
            "spotifySpDc",
            "meldSpotifyAccount",
            "meldSpotifyHashes",
            "meldSpotifyLikesAccount",
            "meldSpotifyLikesFingerprint",
            "meldSpotifyLikesSyncedAt",
            "meldSpotifyLikesFirstImportAt",
            "meldSpotifyLikeOriginsVersion",
            "meldHeldLikesJson",
            "meldManualMatches",
            "meldSpotifyQueueSource",
            "meldSpotifySorts",
            "meldSpotifyHomeOrder",
            "meldSpotifyAutoOrder",
            "meldSpotifyKeptDownloads"
    )));

    private static volatile Field cachedFilesField;
    private static volatile boolean filesFieldResolved;

    private ChannelSettingsRouter() {
    }

    /**
     * Returns whether the given preference key is isolated per YouTube channel.
     */
    public static boolean isIsolatedKey(String key) {
        return key != null && ISOLATED_KEYS.contains(key);
    }

    /**
     * Hooked into {@code AndroidSecureSettings} so channel-scoped Spotify credentials
     * ({@code spotifySession__ch_<hash>}, {@code spotifySpDc__ch_<hash>}) stay AES-GCM
     * Keystore-encrypted rather than falling back to plaintext DataStore.
     */
    public static boolean isSecureKey(boolean alreadySecure, String key) {
        if (alreadySecure) {
            return true;
        }
        return key != null && (key.startsWith("spotifySession__ch_") || key.startsWith("spotifySpDc__ch_"));
    }

    /**
     * Returns a channel-scoped preference key when on a secondary channel, or the original key
     * when on the primary channel or when the key belongs to global app settings.
     */
    public static String scopeKey(String key) {
        if (key == null || !ISOLATED_KEYS.contains(key)) {
            return key;
        }
        String hash = ChannelIsolationManager.getActiveChannelHash();
        if (hash == null || hash.isEmpty()) {
            return key;
        }
        return key + "__ch_" + hash;
    }

    /**
     * Scopes {@code key} for {@code AndroidFileSettings} methods and lazily registers an
     * {@link AtomicFile} entry in {@code AndroidFileSettings.files} when the original key is a
     * blob-backed setting (e.g. {@code likedSongsJson}, {@code persistentPlaybackState},
     * {@code persistentPlaybackPosition}, {@code lastHomePageJson}).
     */
    @SuppressWarnings("unchecked")
    public static String scopeKeyForFileSettings(Object fileSettings, String key) {
        String scoped = scopeKey(key);
        if (scoped == null || scoped.equals(key) || fileSettings == null) {
            return scoped;
        }
        try {
            Map<String, Object> files = getFilesMap(fileSettings);
            if (files != null) {
                synchronized (files) {
                    if (!files.containsKey(scoped)) {
                        Object baseObj = files.get(key);
                        if (baseObj instanceof AtomicFile) {
                            File baseFile = ((AtomicFile) baseObj).getBaseFile();
                            File parent = baseFile.getParentFile();
                            if (parent != null) {
                                files.put(scoped, new AtomicFile(new File(parent, scoped)));
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not register scoped blob file for " + key, t);
        }
        return scoped;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getFilesMap(Object fileSettings) {
        try {
            Field field = cachedFilesField;
            if (!filesFieldResolved) {
                field = findFilesField(fileSettings.getClass());
                cachedFilesField = field;
                filesFieldResolved = true;
            }
            if (field == null) {
                return null;
            }
            Object value = field.get(fileSettings);
            if (value instanceof Map) {
                return (Map<String, Object>) value;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed accessing AndroidFileSettings.files", t);
        }
        return null;
    }

    private static Field findFilesField(Class<?> clazz) {
        // Prefer exact name "files", fall back to first Map field holding AtomicFile entries.
        try {
            Field f = clazz.getDeclaredField("files");
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException ignored) {
        }
        for (Field f : clazz.getDeclaredFields()) {
            if (Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }
}
