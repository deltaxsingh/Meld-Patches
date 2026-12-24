package com.meld.extension.channelisolation;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Keeps downloaded song and audio cache metadata ({@code cached_audio} and {@code format} tables)
 * synchronized across all channel-partitioned Room databases so offline downloads and audio cache
 * remain globally shared across YouTube channels.
 */
@SuppressWarnings("unused")
public final class DownloadMetadataSync {
    private static final String TAG = "MeldDownloadSync";
    private static final String TABLE_CACHED_AUDIO = "cached_audio";
    private static final String TABLE_FORMAT = "format";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "meld-download-sync");
            t.setDaemon(true);
            return t;
        }
    });

    private DownloadMetadataSync() {
    }

    /**
     * Schedules an asynchronous merge of {@code cached_audio} and {@code format} metadata from
     * all other known channel databases (including {@code song.db}) into {@code activeDbName}.
     *
     * <p>Because Room creates and migrates a database lazily on its first query, this waits
     * briefly with backoff if {@code activeDbName} does not yet have the {@code cached_audio}
     * table initialized.</p>
     */
    public static void scheduleSyncToActive(final Context context, final String activeDbName) {
        if (context == null || activeDbName == null || activeDbName.isEmpty()) {
            return;
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                syncToTargetWithRetry(appCtx, activeDbName);
            }
        });
    }

    /**
     * Hooked from {@code AudioCacheManager.<init>} so whenever a channel's cache manager is
     * constructed, its database is ensured to contain all globally downloaded/cached songs.
     */
    public static void onAudioCacheManagerCreated(Context context) {
        if (context == null) {
            return;
        }
        ChannelIsolationManager.init(context);
        scheduleSyncToActive(context, ChannelIsolationManager.getActiveDatabaseName());
    }

    /**
     * Hooked from {@code DatabaseDao_Impl.upsert(CachedAudioEntity, Continuation)} to propagate
     * newly downloaded or cached songs to all other channel databases.
     */
    public static void onCachedAudioUpserted(Object cachedAudioEntity) {
        if (cachedAudioEntity == null) {
            return;
        }
        final Context appCtx = ChannelIsolationManager.getAppContext();
        if (appCtx == null) {
            return;
        }
        final ContentValues values = extractCachedAudioValues(cachedAudioEntity);
        if (values == null || !values.containsKey("songId")) {
            return;
        }
        final String activeDbName = ChannelIsolationManager.getActiveDatabaseName();
        EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                propagateUpsertToOtherDatabases(appCtx, activeDbName, values);
            }
        });
    }

    /**
     * Hooked from {@code AudioCacheManager.deleteEntry(CachedAudioEntity, ...)} or
     * {@code AudioCacheManager.clearAudio(String, ...)} to propagate removals across channel DBs.
     */
    public static void onCachedAudioRemoved(Object entityOrSongId) {
        if (entityOrSongId == null) {
            return;
        }
        final String songId = extractSongId(entityOrSongId);
        if (songId == null || songId.isEmpty()) {
            return;
        }
        final Context appCtx = ChannelIsolationManager.getAppContext();
        if (appCtx == null) {
            return;
        }
        final String activeDbName = ChannelIsolationManager.getActiveDatabaseName();
        EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                propagateDeleteToOtherDatabases(appCtx, activeDbName, songId);
            }
        });
    }

    /**
     * Hooked from {@code AudioCacheManager.clearCache(...)} to remove {@code CACHE} metadata
     * entries across all other channel databases while preserving {@code DOWNLOAD} entries.
     */
    public static void onAudioCacheCleared() {
        final Context appCtx = ChannelIsolationManager.getAppContext();
        if (appCtx == null) {
            return;
        }
        final String activeDbName = ChannelIsolationManager.getActiveDatabaseName();
        EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                propagateClearCacheToOtherDatabases(appCtx, activeDbName);
            }
        });
    }

    private static void syncToTargetWithRetry(Context context, String targetDbName) {
        File targetFile = context.getDatabasePath(targetDbName);
        boolean ready = false;
        for (int attempt = 0; attempt < 24; attempt++) {
            if (isDatabaseInitializedWithTable(targetFile, TABLE_CACHED_AUDIO)) {
                ready = true;
                break;
            }
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!ready) {
            return;
        }

        Set<String> known = ChannelIsolationManager.getKnownDatabaseNames(context);
        for (String sourceDbName : known) {
            if (targetDbName.equals(sourceDbName)) {
                continue;
            }
            File sourceFile = context.getDatabasePath(sourceDbName);
            if (!isDatabaseInitializedWithTable(sourceFile, TABLE_CACHED_AUDIO)) {
                continue;
            }
            mergeTables(sourceFile, targetFile);
        }
    }

    private static void mergeTables(File sourceFile, File targetFile) {
        SQLiteDatabase targetDb = null;
        boolean attached = false;
        try {
            targetDb = openReadWrite(targetFile);
            if (targetDb == null) {
                return;
            }
            List<String> targetCacheCols = readTableColumns(targetDb, "main", TABLE_CACHED_AUDIO);
            List<String> targetFormatCols = readTableColumns(targetDb, "main", TABLE_FORMAT);
            if (targetCacheCols.isEmpty()) {
                return;
            }

            targetDb.execSQL("ATTACH DATABASE ? AS src_sync", new Object[]{sourceFile.getAbsolutePath()});
            attached = true;

            List<String> sourceCacheCols = readTableColumns(targetDb, "src_sync", TABLE_CACHED_AUDIO);
            List<String> commonCacheCols = intersect(targetCacheCols, sourceCacheCols);
            if (!commonCacheCols.isEmpty() && commonCacheCols.contains("songId")) {
                String colList = joinColumns(commonCacheCols);
                targetDb.beginTransaction();
                try {
                    // Insert any downloaded/cached entries missing from the target channel DB.
                    targetDb.execSQL(
                            "INSERT OR IGNORE INTO main." + TABLE_CACHED_AUDIO + " (" + colList + ") "
                                    + "SELECT " + colList + " FROM src_sync." + TABLE_CACHED_AUDIO
                    );
                    // Upgrade existing CACHE entries in target if source holds a DOWNLOAD for the same songId.
                    if (commonCacheCols.contains("kind")) {
                        targetDb.execSQL(
                                "INSERT OR REPLACE INTO main." + TABLE_CACHED_AUDIO + " (" + colList + ") "
                                        + "SELECT " + colList + " FROM src_sync." + TABLE_CACHED_AUDIO + " s "
                                        + "WHERE s.kind = 'DOWNLOAD' AND EXISTS ("
                                        + "SELECT 1 FROM main." + TABLE_CACHED_AUDIO + " t "
                                        + "WHERE t.songId = s.songId AND t.kind != 'DOWNLOAD')"
                        );
                    }
                    // Also copy format metadata rows so playback format info stays shared.
                    List<String> sourceFormatCols = readTableColumns(targetDb, "src_sync", TABLE_FORMAT);
                    List<String> commonFormatCols = intersect(targetFormatCols, sourceFormatCols);
                    if (!commonFormatCols.isEmpty() && commonFormatCols.contains("id")) {
                        String fmtList = joinColumns(commonFormatCols);
                        targetDb.execSQL(
                                "INSERT OR IGNORE INTO main." + TABLE_FORMAT + " (" + fmtList + ") "
                                        + "SELECT " + fmtList + " FROM src_sync." + TABLE_FORMAT
                        );
                    }
                    targetDb.setTransactionSuccessful();
                } finally {
                    targetDb.endTransaction();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed merging download metadata from " + sourceFile.getName()
                    + " to " + targetFile.getName(), t);
        } finally {
            if (targetDb != null) {
                if (attached) {
                    try {
                        targetDb.execSQL("DETACH DATABASE src_sync");
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    targetDb.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void propagateUpsertToOtherDatabases(
            Context context,
            String activeDbName,
            ContentValues values
    ) {
        Set<String> known = ChannelIsolationManager.getKnownDatabaseNames(context);
        for (String dbName : known) {
            if (dbName.equals(activeDbName)) {
                continue;
            }
            File file = context.getDatabasePath(dbName);
            if (!isDatabaseInitializedWithTable(file, TABLE_CACHED_AUDIO)) {
                continue;
            }
            SQLiteDatabase db = null;
            try {
                db = openReadWrite(file);
                if (db == null) {
                    continue;
                }
                List<String> cols = readTableColumns(db, "main", TABLE_CACHED_AUDIO);
                ContentValues filtered = new ContentValues();
                for (String col : cols) {
                    if (values.containsKey(col)) {
                        Object v = values.get(col);
                        if (v == null) {
                            filtered.putNull(col);
                        } else if (v instanceof String) {
                            filtered.put(col, (String) v);
                        } else if (v instanceof Long) {
                            filtered.put(col, (Long) v);
                        } else if (v instanceof Integer) {
                            filtered.put(col, (Integer) v);
                        }
                    }
                }
                if (filtered.size() > 0) {
                    db.insertWithOnConflict(TABLE_CACHED_AUDIO, null, filtered, SQLiteDatabase.CONFLICT_REPLACE);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed propagating cached_audio upsert to " + dbName, t);
            } finally {
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static void propagateDeleteToOtherDatabases(
            Context context,
            String activeDbName,
            String songId
    ) {
        Set<String> known = ChannelIsolationManager.getKnownDatabaseNames(context);
        for (String dbName : known) {
            if (dbName.equals(activeDbName)) {
                continue;
            }
            File file = context.getDatabasePath(dbName);
            if (!isDatabaseInitializedWithTable(file, TABLE_CACHED_AUDIO)) {
                continue;
            }
            SQLiteDatabase db = null;
            try {
                db = openReadWrite(file);
                if (db != null) {
                    db.delete(TABLE_CACHED_AUDIO, "songId = ?", new String[]{songId});
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed propagating cached_audio delete to " + dbName, t);
            } finally {
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static void propagateClearCacheToOtherDatabases(Context context, String activeDbName) {
        Set<String> known = ChannelIsolationManager.getKnownDatabaseNames(context);
        for (String dbName : known) {
            if (dbName.equals(activeDbName)) {
                continue;
            }
            File file = context.getDatabasePath(dbName);
            if (!isDatabaseInitializedWithTable(file, TABLE_CACHED_AUDIO)) {
                continue;
            }
            SQLiteDatabase db = null;
            try {
                db = openReadWrite(file);
                if (db != null) {
                    db.delete(TABLE_CACHED_AUDIO, "kind = ?", new String[]{"CACHE"});
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed propagating clearCache to " + dbName, t);
            } finally {
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static boolean isDatabaseInitializedWithTable(File file, String tableName) {
        if (file == null || !file.isFile() || file.length() == 0L) {
            return false;
        }
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            if (db.getVersion() <= 0) {
                return false;
            }
            c = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                    new String[]{tableName}
            );
            return c.moveToFirst();
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static SQLiteDatabase openReadWrite(File file) {
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    file.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READWRITE
            );
            db.rawQuery("PRAGMA busy_timeout = 3000", null).close();
            return db;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to open database " + file.getName(), t);
            return null;
        }
    }

    private static List<String> readTableColumns(SQLiteDatabase db, String schema, String table) {
        List<String> cols = new ArrayList<>();
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA " + schema + ".table_info(" + table + ")", null);
            int nameIdx = c.getColumnIndex("name");
            if (nameIdx >= 0) {
                while (c.moveToNext()) {
                    cols.add(c.getString(nameIdx));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return cols;
    }

    private static List<String> intersect(List<String> a, List<String> b) {
        Set<String> bSet = new LinkedHashSet<>(b);
        List<String> result = new ArrayList<>();
        for (String col : a) {
            if (bSet.contains(col)) {
                result.add(col);
            }
        }
        return result;
    }

    private static String joinColumns(List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('`').append(cols.get(i)).append('`');
        }
        return sb.toString();
    }

    private static ContentValues extractCachedAudioValues(Object entity) {
        try {
            ContentValues cv = new ContentValues();
            Class<?> clazz = entity.getClass();
            putStringField(cv, clazz, entity, "songId");
            putStringField(cv, clazz, entity, "title");
            putStringField(cv, clazz, entity, "artist");
            putStringField(cv, clazz, entity, "album");
            putStringField(cv, clazz, entity, "thumbnailUrl");
            putStringField(cv, clazz, entity, "filePath");
            putStringField(cv, clazz, entity, "mimeType");
            putLongField(cv, clazz, entity, "fileSize");
            putLongField(cv, clazz, entity, "cachedAt");
            putLongField(cv, clazz, entity, "lastAccessedAt");
            putStringField(cv, clazz, entity, "cacheLocation");
            putStringField(cv, clazz, entity, "kind");
            return cv;
        } catch (Throwable t) {
            Log.w(TAG, "Failed extracting CachedAudioEntity fields", t);
            return null;
        }
    }

    private static String extractSongId(Object entityOrSongId) {
        if (entityOrSongId instanceof String) {
            return (String) entityOrSongId;
        }
        try {
            Field f = entityOrSongId.getClass().getDeclaredField("songId");
            f.setAccessible(true);
            Object val = f.get(entityOrSongId);
            return (val instanceof String) ? (String) val : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void putStringField(ContentValues cv, Class<?> clazz, Object obj, String name) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            Object val = f.get(obj);
            if (val == null) {
                cv.putNull(name);
            } else {
                cv.put(name, val.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void putLongField(ContentValues cv, Class<?> clazz, Object obj, String name) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            Object val = f.get(obj);
            if (val instanceof Number) {
                cv.put(name, ((Number) val).longValue());
            }
        } catch (Throwable ignored) {
        }
    }
}
