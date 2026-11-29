package app.danielphan2003.patches.zalo.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    /** Java helpers used by the Zalo patches, built from extensions/zalo. */
    const val EXTENSION = "extensions/zalo.mpe"

    val COMPATIBILITY_ZALO = Compatibility(
        name = "Zalo",
        packageName = "com.zing.zalo",
        description = "Messaging and calling app.",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x0068FF,
        signatures = setOf(
            "d86efe151e09bf4ca8440cb3bfa0a81be2544f70c78587daf0266dfca2fa25df",
        ),
        targets = listOf(
            AppTarget(version = "26.11.01", versionCode = 261101901),
        ),
    )
}
