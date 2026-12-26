package com.meld.patches.channelisolation

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.meld.patches.shared.Constants.COMPATIBILITY_MELD
import com.meld.patches.shared.Constants.COMPATIBILITY_METROLIST

private const val MANAGER_CLASS = "Lcom/meld/extension/channelisolation/ChannelIsolationManager;"
private const val SETTINGS_ROUTER_CLASS = "Lcom/meld/extension/channelisolation/ChannelSettingsRouter;"
private const val DOWNLOAD_SYNC_CLASS = "Lcom/meld/extension/channelisolation/DownloadMetadataSync;"
private const val SWITCH_COORDINATOR_CLASS = "Lcom/meld/extension/channelisolation/ChannelSwitchCoordinator;"
private const val STREAMLINED_SWITCHER_CLASS = "Lcom/meld/extension/channelisolation/StreamlinedChannelSwitcher;"
private const val DEBUG_LOG_CLASS = "Lcom/meld/extension/channelisolation/ChannelDebugLog;"

@Suppress("unused")
val channelIsolationPatch = patch(
    name = "Channel Isolation",
    description = "Per-channel local data isolation (listening history, search, playlists, queue, paired Spotify accounts) with a streamlined native channel switcher.",
    default = true,
) {
    compatibleWith(
        COMPATIBILITY_MELD,
        COMPATIBILITY_METROLIST,
    )

    extendWith("extensions/extension.mpe")

    val debugMode by booleanOption(
        key = "debugMode",
        default = false,
        title = "Debug mode",
        description = "Enables verbose channel-switcher diagnostics (with secrets masked), adds a Debug Log viewer button, and displays errors instead of silently falling back to the WebView switcher.",
    )

    execute {
        // 1. Initialize channel isolation state early in Application.onCreate() before Settings/Koin init.
        val debugInit = if (debugMode == true) {
            "invoke-static {}, $DEBUG_LOG_CLASS->enable()V\n"
        } else {
            ""
        }
        AppOnCreateFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0}, $MANAGER_CLASS->init(Landroid/content/Context;)V
                $debugInit
            """,
        )

        // Ensure AuthManager has a callable no-arg constructor even when R8 inlines AuthManager.<init>()
        // into Object.<init>() in release APKs so StreamlinedChannelSwitcher can invoke fetchAccounts
        // and validateAndSaveCredentials cleanly.
        AuthManagerSyncToInnerTubeFingerprint.classDef.let { authClass ->
            val hasNoArgCtor = authClass.methods.any { it.name == "<init>" && it.parameterTypes.isEmpty() }
            if (!hasNoArgCtor) {
                val ctor = MutableMethod(
                    ImmutableMethod(
                        "Lcom/metrolist/shared/auth/AuthManager;",
                        "<init>",
                        emptyList(),
                        "V",
                        AccessFlags.PUBLIC.value or AccessFlags.CONSTRUCTOR.value,
                        null,
                        null,
                        ImmutableMethodImplementation(
                            1,
                            emptyList(),
                            null,
                            null,
                        ),
                    ),
                )
                ctor.addInstructions(
                    0,
                    """
                        invoke-direct {p0}, Ljava/lang/Object;-><init>()V
                        return-void
                    """,
                )
                authClass.methods.add(ctor)
            }
        }

        // 2. Partition Room MusicDatabase (song.db) and Meld's Spotify database (meld.db) per active
        //    channel, keeping existing song.db and meld.db bound to the primary channel.
        hookDatabasePathLookup(GetDatabaseBuilderFingerprint.method, "song.db")
        hookDatabasePathLookup(CheckAndroidDatabaseVersionFingerprint.method, "song.db")
        MeldDatabaseBuilderFingerprint.methodOrNull?.let { meldDbMethod ->
            hookDatabasePathLookup(meldDbMethod, "meld.db")
        }

        // 3. Observe YouTube channel session activation/transitions in AuthManager.syncToInnerTube.
        AuthManagerSyncToInnerTubeFingerprint.method.apply {
            val isStatic = AccessFlags.STATIC.isSet(accessFlags)
            val dataSyncReg = if (isStatic) "p2" else "p3"
            val authUserReg = if (isStatic) "p3" else "p4"
            addInstructions(
                0,
                """
                    invoke-static {$dataSyncReg, $authUserReg}, $SWITCH_COORDINATOR_CLASS->onSessionSynced(Ljava/lang/String;Ljava/lang/String;)V
                """,
            )
        }

        // 4. Hook the existing channel switcher commit flow in LoginScreen$finalizeLogin right
        //    after WebView cleanup and before the isSwitchingChannel branch.
        LoginScreenFinalizeLoginFingerprint.method.apply {
            val instructions = implementation!!.instructions
            val clearFormIndex = instructions.indexOfFirst { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == "Landroid/webkit/WebView;" && ref.name == "clearFormData"
            }
            require(clearFormIndex >= 0) { "clearFormData call not found in LoginScreen\$finalizeLogin" }

            // Immediately after WebView cleanup is `if-eqz vIsSwitching, :relaunch`.
            var ifEqzIndex = -1
            for (i in (clearFormIndex + 1) until instructions.size) {
                if (instructions[i].opcode == Opcode.IF_EQZ) {
                    ifEqzIndex = i
                    break
                }
            }
            require(ifEqzIndex >= 0) { "isSwitchingChannel branch not found in LoginScreen\$finalizeLogin" }
            val isSwitchingReg = (instructions[ifEqzIndex] as OneRegisterInstruction).registerA

            // Locate `context.getPackageManager()` in the relaunch branch to obtain the live Context register.
            var contextReg = -1
            for (i in (ifEqzIndex + 1) until instructions.size) {
                val ref = (instructions[i] as? ReferenceInstruction)?.reference as? MethodReference
                if (ref?.definingClass == "Landroid/content/Context;" && ref.name == "getPackageManager") {
                    contextReg = (instructions[i] as FiveRegisterInstruction).registerC
                    break
                }
            }
            require(contextReg >= 0) { "Context register not found in LoginScreen\$finalizeLogin" }

            addInstructions(
                ifEqzIndex,
                """
                    invoke-static {v$contextReg, v$isSwitchingReg}, $SWITCH_COORDINATOR_CLASS->onLoginFinalized(Landroid/content/Context;Z)V
                """,
            )
        }

        // 5. Namespace channel-isolated preference keys (including per-channel Spotify pairing) in
        //    AndroidFileSettings while keeping all global app settings shared, and keep scoped
        //    Spotify sessions AES-GCM encrypted in AndroidSecureSettings.
        hookFileSettingsKey(FileSettingsGetStringOrNullFingerprint.method)
        hookFileSettingsKey(FileSettingsPutStringFingerprint.method)
        hookFileSettingsKey(FileSettingsRemoveFingerprint.method)
        hookFileSettingsKey(FileSettingsHasKeyFingerprint.method)
        hookFileSettingsKey(FileSettingsGetBooleanFingerprint.method)
        hookFileSettingsKey(FileSettingsPutBooleanFingerprint.method)
        hookFileSettingsKey(FileSettingsGetIntFingerprint.method)
        hookFileSettingsKey(FileSettingsPutIntFingerprint.method)
        hookFileSettingsKey(FileSettingsGetLongFingerprint.method)
        hookFileSettingsKey(FileSettingsPutLongFingerprint.method)

        hookSecureSettingsContains(SecureSettingsGetStringOrNullFingerprint.method)
        hookSecureSettingsContains(SecureSettingsPutStringFingerprint.method)
        hookSecureSettingsContains(SecureSettingsRemoveFingerprint.method)
        hookSecureSettingsContains(SecureSettingsHasKeyFingerprint.method)

        // 6. Track open MusicDatabase instances, rebind SongMetadataState, and keep downloaded
        //    song / audio cache metadata synchronized across all channel databases.
        AudioCacheManagerInitFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p1, p2}, $SWITCH_COORDINATOR_CLASS->onDatabaseReady(Landroid/content/Context;Ljava/lang/Object;)V
            """,
        )

        UpsertCachedAudioFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p1}, $DOWNLOAD_SYNC_CLASS->onCachedAudioUpserted(Ljava/lang/Object;)V
            """,
        )

        AudioCacheManagerDeleteEntryFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p1}, $DOWNLOAD_SYNC_CLASS->onCachedAudioRemoved(Ljava/lang/Object;)V
            """,
        )

        AudioCacheManagerClearAudioFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p1}, $DOWNLOAD_SYNC_CLASS->onCachedAudioRemoved(Ljava/lang/Object;)V
            """,
        )

        AudioCacheManagerClearCacheFingerprint.method.addInstructions(
            0,
            """
                invoke-static {}, $DOWNLOAD_SYNC_CLASS->onAudioCacheCleared()V
            """,
        )

        // 7. Intercept Navigator.navigate(Screen.SwitchChannel) to show the streamlined native
        //    channel switcher dialog directly over the app (skipping the music.youtube.com WebView),
        //    and hook AccountMenu so backing out from the switcher cleanly reopens the Account Menu.
        NavigatorNavigateFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0, p1}, $STREAMLINED_SWITCHER_CLASS->shouldInterceptNavigation(Ljava/lang/Object;Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :proceed
                return-void
                :proceed
                nop
            """,
        )

        AccountMenuFingerprint.methodOrNull?.addInstructions(
            0,
            """
                invoke-static/range {p0 .. p0}, $STREAMLINED_SWITCHER_CLASS->onAccountMenuComposed(Ljava/lang/Object;)V
                invoke-static/range {p3 .. p3}, $STREAMLINED_SWITCHER_CLASS->wrapAccountMenuSwitchChannel(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Lkotlin/jvm/functions/Function0;
                move-object/from16 p3, v0
            """,
        )

        YouTubeSyncStateFailedFingerprint.methodOrNull?.let { failedMethod ->
            val opReg = if (AccessFlags.STATIC.isSet(failedMethod.accessFlags)) "p0" else "p1"
            failedMethod.addInstructions(
                0,
                """
                    invoke-static {$opReg}, $DEBUG_LOG_CLASS->onYouTubeSyncFailed(Ljava/lang/String;)V
                """,
            )
        }
    }
}

/**
 * Inserts a {@code ChannelIsolationManager.resolveDatabaseName(context, dbName)} call directly
 * before the {@code Context.getDatabasePath(String)} call associated with {@code targetDbName}.
 */
private fun hookDatabasePathLookup(
    method: MutableMethod,
    targetDbName: String,
) {
    val instructions = method.implementation!!.instructions
    val dbStringIndex = instructions.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? StringReference
        ref?.string == targetDbName
    }
    require(dbStringIndex >= 0) { "\"$targetDbName\" string not found in ${method.definingClass}->${method.name}" }

    var callIndex = -1
    for (i in (dbStringIndex + 1) until instructions.size) {
        val ref = (instructions[i] as? ReferenceInstruction)?.reference as? MethodReference
        if (ref?.definingClass == "Landroid/content/Context;" && ref.name == "getDatabasePath") {
            callIndex = i
            break
        }
    }
    require(callIndex >= 0) {
        "Context.getDatabasePath after \"$targetDbName\" not found in ${method.definingClass}->${method.name}"
    }

    val callInsn = instructions[callIndex] as FiveRegisterInstruction
    val contextReg = callInsn.registerC
    val dbNameReg = callInsn.registerD

    method.addInstructions(
        callIndex,
        """
            invoke-static {v$contextReg, v$dbNameReg}, $MANAGER_CLASS->resolveDatabaseName(Landroid/content/Context;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$dbNameReg
        """,
    )
}

/**
 * Rewrites the {@code String} preference key parameter of an {@code AndroidFileSettings} method
 * via {@code ChannelSettingsRouter.scopeKeyForFileSettings(this, key)}.
 *
 * Dynamically locates the {@code Ljava/lang/String;} parameter register (accounting for wide
 * {@code J}/{@code D} parameters and R8 parameter reordering).
 */
private fun hookFileSettingsKey(method: MutableMethod) {
    var regIndex = 1 // p0 is `this`
    var keyReg = -1
    for (paramType in method.parameterTypes) {
        val typeStr = paramType.toString()
        if (typeStr == "Ljava/lang/String;") {
            keyReg = regIndex
            break
        }
        regIndex += if (typeStr == "J" || typeStr == "D") 2 else 1
    }
    require(keyReg >= 0) { "String key parameter not found in ${method.definingClass}->${method.name}" }

    method.addInstructions(
        0,
        """
            invoke-static {p0, p$keyReg}, $SETTINGS_ROUTER_CLASS->scopeKeyForFileSettings(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;
            move-result-object p$keyReg
        """,
    )
}

/**
 * Extends {@code secureSettingsKeys.contains(key)} inside {@code AndroidSecureSettings} so
 * channel-scoped Spotify credential keys ({@code spotifySession__ch_*}) remain AES-GCM encrypted.
 */
private fun hookSecureSettingsContains(method: MutableMethod) {
    val instructions = method.implementation!!.instructions
    val containsIndex = instructions.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
        ref?.definingClass == "Ljava/util/Set;" && ref.name == "contains"
    }
    require(containsIndex >= 0) { "Set.contains not found in ${method.definingClass}->${method.name}" }
    require(containsIndex + 1 < instructions.size && instructions[containsIndex + 1].opcode == Opcode.MOVE_RESULT) {
        "move-result after Set.contains not found in ${method.definingClass}->${method.name}"
    }

    val keyReg = (instructions[containsIndex] as FiveRegisterInstruction).registerD
    val boolReg = (instructions[containsIndex + 1] as OneRegisterInstruction).registerA

    method.addInstructions(
        containsIndex + 2,
        """
            invoke-static {v$boolReg, v$keyReg}, $SETTINGS_ROUTER_CLASS->isSecureKey(ZLjava/lang/String;)Z
            move-result v$boolReg
        """,
    )
}
