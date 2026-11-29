package app.morphe.patches.tiktok.misc.update

import app.danielphan2003.patches.zalo.shared.Constants.COMPATIBILITY_ZALO
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.intOption
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patches.shared.compat.AppCompatibilities

@Suppress("unused")
val changeVersionCodePatch = resourcePatch(
    name = "Change version code",
    description = "Sets android:versionCode in AndroidManifest.xml so a rebuild of the same release installs as an update.",
    default = false,
) {
    category("Performance")
    compatibleWith(*AppCompatibilities.tiktokAndSea(), COMPATIBILITY_ZALO)

    val versionCodeOption by intOption(
        key = "versionCode",
        title = "Version code",
        description = "Positive integer versionCode to write into AndroidManifest.xml.",
        required = true,
    )

    execute {
        val targetCode = versionCodeOption?.takeIf { it > 0 }
            ?: throw PatchException("Change version code: versionCode must be a positive integer")
        document("AndroidManifest.xml").use { xml ->
            val attributes = xml.documentElement.attributes
            val versionCode = (0 until attributes.length)
                .map { attributes.item(it) }
                .singleOrNull { it.nodeName.substringAfterLast(':') == "versionCode" }
                ?: throw PatchException("TikTok manifest has no version code")
            versionCode.nodeValue = targetCode.toString()
        }
        document("AndroidManifest.xml").use { xml ->
            val attributes = xml.documentElement.attributes
            check(
                (0 until attributes.length)
                    .map { attributes.item(it) }
                    .singleOrNull { it.nodeName.substringAfterLast(':') == "versionCode" }
                    ?.nodeValue == targetCode.toString(),
            ) { "Changed TikTok version code was not saved" }
        }
    }
}
