package com.meld.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

object Constants {
    val COMPATIBILITY_MELD = Compatibility(
        name = "Meld",
        packageName = "com.meld.app",
        apkFileType = ApkFileType.APK,
        appIconColor = 0x1A1A2E,
        targets = listOf(
            AppTarget(
                version = null,
            ),
            AppTarget(
                version = "1.0.3",
            ),
        ),
    )

    val COMPATIBILITY_METROLIST = Compatibility(
        name = "Metrolist",
        packageName = "com.metrolist.music",
        apkFileType = ApkFileType.APK,
        appIconColor = 0x1C1B1F,
        targets = listOf(
            AppTarget(
                version = null,
            ),
            AppTarget(
                version = "14.2.0",
            ),
        ),
    )
}
