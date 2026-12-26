package com.meld.patches.channelisolation

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

/**
 * Matches {@code com.metrolist.android.App.onCreate()} to initialize persisted channel state
 * before Koin or Settings are accessed.
 */
internal object AppOnCreateFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/App;",
    name = "onCreate",
    returnType = "V",
    parameters = listOf(),
)

/**
 * Matches {@code getDatabaseBuilder(context: Any?)} in {@code com.metrolist.shared.db}
 * (either {@code MusicDatabase_androidKt} or R8-merged {@code HistorySongKt}).
 */
internal object GetDatabaseBuilderFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/db/",
    name = "getDatabaseBuilder",
    parameters = listOf("Ljava/lang/Object;"),
    filters = listOf(
        string("song.db"),
        methodCall(
            definingClass = "Landroid/content/Context;",
            name = "getDatabasePath",
        ),
    ),
)

/**
 * Matches {@code checkAndroidDatabaseVersion(context: Context)} in {@code com.metrolist.shared.db}
 * so database version checks inspect the active channel's database file.
 */
internal object CheckAndroidDatabaseVersionFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/db/",
    name = "checkAndroidDatabaseVersion",
    returnType = "V",
    parameters = listOf("Landroid/content/Context;"),
    filters = listOf(
        string("song.db"),
        methodCall(
            definingClass = "Landroid/content/Context;",
            name = "getDatabasePath",
        ),
    ),
)

/**
 * Matches {@code AuthManager.syncToInnerTube(cookie, visitorData, dataSyncId, authUser, useLoginForBrowse)}
 * to observe YouTube channel session activation and transitions.
 */
internal object AuthManagerSyncToInnerTubeFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/auth/AuthManager;",
    name = "syncToInnerTube",
    returnType = "V",
    parameters = listOf(
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Z",
    ),
)

/**
 * Matches {@code LoginScreen$finalizeLogin} where the existing channel switcher commits a newly
 * selected YouTube channel and returns or relaunches.
 */
internal object LoginScreenFinalizeLoginFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/ui/screens/",
    name = "LoginScreen\$finalizeLogin",
    filters = listOf(
        methodCall(
            definingClass = "Landroid/webkit/WebView;",
            name = "clearFormData",
        ),
        methodCall(
            definingClass = "Landroid/content/Context;",
            name = "getPackageManager",
        ),
    ),
)

/**
 * Matches {@code AndroidFileSettings} preference accessors so per-channel keys (search history,
 * likes, playback queue, feed snapshots) are transparently namespaced per active channel.
 */
internal object FileSettingsGetStringOrNullFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "getStringOrNull",
    returnType = "Ljava/lang/String;",
    parameters = listOf("Ljava/lang/String;"),
)

internal object FileSettingsPutStringFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "putString",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;"),
)

internal object FileSettingsRemoveFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "remove",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;"),
)

internal object FileSettingsHasKeyFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "hasKey",
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;"),
)

internal object FileSettingsGetBooleanFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "getBoolean",
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;", "Z"),
)

internal object FileSettingsPutBooleanFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "putBoolean",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Z"),
)

internal object FileSettingsGetIntFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "getInt",
    returnType = "I",
)

internal object FileSettingsPutIntFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "putInt",
    returnType = "V",
)

internal object FileSettingsGetLongFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "getLong",
    returnType = "J",
)

internal object FileSettingsPutLongFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidFileSettings;",
    name = "putLong",
    returnType = "V",
)

/**
 * Matches {@code AndroidSecureSettings} methods checking {@code secureSettingsKeys.contains(key)}
 * so channel-scoped Spotify sessions ({@code spotifySession__ch_<hash>}) stay AES-GCM encrypted.
 */
internal object SecureSettingsGetStringOrNullFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidSecureSettings;",
    name = "getStringOrNull",
    returnType = "Ljava/lang/String;",
    parameters = listOf("Ljava/lang/String;"),
    filters = listOf(
        methodCall(
            definingClass = "Ljava/util/Set;",
            name = "contains",
        ),
    ),
)

internal object SecureSettingsPutStringFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidSecureSettings;",
    name = "putString",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;"),
    filters = listOf(
        methodCall(
            definingClass = "Ljava/util/Set;",
            name = "contains",
        ),
    ),
)

internal object SecureSettingsRemoveFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidSecureSettings;",
    name = "remove",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;"),
    filters = listOf(
        methodCall(
            definingClass = "Ljava/util/Set;",
            name = "contains",
        ),
    ),
)

internal object SecureSettingsHasKeyFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/settings/AndroidSecureSettings;",
    name = "hasKey",
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;"),
    filters = listOf(
        methodCall(
            definingClass = "Ljava/util/Set;",
            name = "contains",
        ),
    ),
)

/**
 * Optional Meld-only fingerprint matching {@code meld.db} database path resolution
 * (either {@code MeldDatabase_androidKt} or R8-inlined in {@code MeldModuleKt}).
 */
internal object MeldDatabaseBuilderFingerprint : Fingerprint(
    definingClass = "Lcom/meld/",
    filters = listOf(
        string("meld.db"),
        methodCall(
            definingClass = "Landroid/content/Context;",
            name = "getDatabasePath",
        ),
    ),
)

/**
 * Matches {@code AudioCacheManager.<init>(Context, MusicDatabase)} to seed shared download/cache
 * metadata into newly opened channel databases.
 */
internal object AudioCacheManagerInitFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/playback/AudioCacheManager;",
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "Landroid/content/Context;",
        "Lcom/metrolist/shared/db/MusicDatabase;",
    ),
)

/**
 * Matches {@code DatabaseDao_Impl.upsert(CachedAudioEntity, Continuation)} to propagate new
 * downloads and cached audio metadata across all channel databases.
 */
internal object UpsertCachedAudioFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/db/daos/DatabaseDao_Impl;",
    name = "upsert",
    parameters = listOf(
        "Lcom/metrolist/shared/db/entities/CachedAudioEntity;",
        "L",
    ),
)

/**
 * Matches {@code AudioCacheManager.deleteEntry(CachedAudioEntity, Continuation)} to propagate
 * deleted downloads/cache entries across all channel databases.
 */
internal object AudioCacheManagerDeleteEntryFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/playback/AudioCacheManager;",
    name = "deleteEntry",
    parameters = listOf(
        "Lcom/metrolist/shared/db/entities/CachedAudioEntity;",
        "L",
    ),
)

/**
 * Matches {@code AudioCacheManager.clearAudio(String, Continuation)} to propagate single-song
 * cache/download removals across all channel databases.
 */
internal object AudioCacheManagerClearAudioFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/playback/AudioCacheManager;",
    name = "clearAudio",
    parameters = listOf(
        "Ljava/lang/String;",
        "L",
    ),
)

/**
 * Matches {@code AudioCacheManager.clearCache(Continuation)} to propagate cache-clear operations
 * across all channel databases while keeping downloads intact.
 */
internal object AudioCacheManagerClearCacheFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/android/playback/AudioCacheManager;",
    name = "clearCache",
    parameters = listOf("L"),
)

/**
 * Matches {@code Navigator.navigate(Screen)} to intercept {@code Screen.SwitchChannel} and present
 * the streamlined native channel switcher directly over the app without opening the WebView.
 */
internal object NavigatorNavigateFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/ui/navigation/Navigator;",
    name = "navigate",
    returnType = "V",
    parameters = listOf("Lcom/metrolist/shared/ui/navigation/Screen;"),
)

/**
 * Matches the Android {@code AccountMenu} composable (which R8 merges into varying {@code *Kt}
 * classes) to capture {@code showAccountMenu} and tag switch requests originating from the Account
 * Menu so backing out cleanly reopens it.
 */
internal object AccountMenuFingerprint : Fingerprint(
    name = "AccountMenu",
    returnType = "V",
    parameters = listOf(
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function0;",
        "L",
        "I",
    ),
)

/**
 * Optional diagnostic hook matching {@code YouTubeSyncState.failed(operation, retry)} to record
 * which YouTube Music sync operation failed in {@code ChannelDebugLog}.
 */
internal object YouTubeSyncStateFailedFingerprint : Fingerprint(
    definingClass = "Lcom/metrolist/shared/auth/YouTubeSyncState;",
    name = "failed",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Lkotlin/jvm/functions/Function1;"),
)


