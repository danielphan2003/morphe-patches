package app.danielphan2003.patches.zalo.privacy

import app.danielphan2003.patches.zalo.shared.Constants.COMPATIBILITY_ZALO
import app.danielphan2003.patches.zalo.shared.Constants.EXTENSION
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.w3c.dom.Element

private const val TELEMETRY_HOOKS = "Lapp/danielphan2003/patches/zalo/TelemetryHooks;"
private const val CRASHLYTICS_API = "Lcom/google/firebase/crashlytics/FirebaseCrashlytics;"
private const val CRASHLYTICS_NDK = "Lcom/google/firebase/crashlytics/ndk/FirebaseCrashlyticsNdk;"
private const val CRASHLYTICS_NDK_REGISTRAR = "Lcom/google/firebase/crashlytics/ndk/CrashlyticsNdkRegistrar;"
private const val CRASHLYTICS_JNI_API = "Lcom/google/firebase/crashlytics/ndk/JniNativeApi;"
private const val ADVERTISING_ID_CLIENT = "Lcom/google/android/gms/ads/identifier/AdvertisingIdClient;"
private const val ADVERTISING_ID_INFO = "Lcom/google/android/gms/ads/identifier/AdvertisingIdClient\$Info;"
private const val ANALYTICS_DB = "Lcom/zing/zalo/analytics/db/AnalyticsRoomDatabase;"

private val CRASHLYTICS_SILENCED = setOf(
    "log",
    "recordException",
    "setCustomKey",
    "setCustomKeys",
    "setUserId",
    "sendUnsentReports",
    "setCrashlyticsCollectionEnabled",
)

private val MANIFEST_COLLECTION_FLAGS = mapOf(
    "firebase_crashlytics_collection_enabled" to "false",
    "firebase_analytics_collection_deactivated" to "true",
    "firebase_analytics_collection_enabled" to "false",
    "google_analytics_adid_collection_enabled" to "false",
    "google_analytics_ssaid_collection_enabled" to "false",
    "google_analytics_default_allow_ad_personalization_signals" to "false",
    "google_analytics_default_allow_ad_user_data" to "false",
    "google_analytics_default_allow_analytics_storage" to "false",
    "google_analytics_default_allow_ad_storage" to "false",
    "firebase_sessions_enabled" to "false",
)

private val REMOVED_INIT_PROVIDERS = setOf(
    "com.google.android.gms.ads.MobileAdsInitProvider",
)

private val INSERT_ENTITY_PARAMS = setOf(
    "Ljava/lang/Object;",
    "Ljava/lang/Iterable;",
    "Ljava/util/Collection;",
    "Ljava/util/List;",
    "[Ljava/lang/Object;",
)

private val disableTelemetryManifestPatch = resourcePatch {
    execute {
        document("AndroidManifest.xml").use { document ->
            val application = document.getElementsByTagName("application").item(0) as Element

            val providers = application.getElementsByTagName("provider")
            for (i in providers.length - 1 downTo 0) {
                val provider = providers.item(i) as Element
                if (provider.getAttribute("android:name") in REMOVED_INIT_PROVIDERS) {
                    provider.parentNode.removeChild(provider)
                }
            }

            val metaData = application.getElementsByTagName("meta-data")
            val existing = LinkedHashMap<String, Element>()
            for (i in 0 until metaData.length) {
                val entry = metaData.item(i) as Element
                if (entry.parentNode == application) {
                    existing[entry.getAttribute("android:name")] = entry
                }
            }

            MANIFEST_COLLECTION_FLAGS.forEach { (name, value) ->
                val entry = existing[name] ?: document.createElement("meta-data").also {
                    it.setAttribute("android:name", name)
                    application.appendChild(it)
                }
                entry.setAttribute("android:value", value)
            }
        }
    }
}

@Suppress("unused")
val disableTelemetryPatch = bytecodePatch(
    name = "Disable telemetry and ad tracking",
    description = "Disables Firebase Crashlytics (including Crashlytics NDK so libcrashlytics-common.so never loads " +
        "or calls ptrace), Firebase Analytics, Advertising ID lookups, Zalo's analytics Room database, and ad tracking.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_ZALO)
    dependsOn(disableTelemetryManifestPatch)
    extendWith(EXTENSION)

    execute {
        patchCrashlytics()
        patchFirebaseAnalytics()
        patchAdvertisingId()
        patchAnalyticsDatabase()
        patchAdsTracking()
    }
}

private fun BytecodePatchContext.patchCrashlytics() {
    // 1. DataCollectionArbiter.isAutomaticDataCollectionEnabled() -> false
    val arbiterClasses = ArrayList<String>()
    classDefForEach { cls ->
        val match = cls.methods.any { m ->
            if (m.name != "<init>") return@any false
            val strings = methodStrings(m)
            "com.google.firebase.crashlytics" in strings &&
                "firebase_crashlytics_collection_enabled" in strings
        }
        if (match) arbiterClasses += cls.type
    }
    val arbiterType = arbiterClasses.singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 Crashlytics arbiter, found $arbiterClasses")
    val arbiter = mutableClassDefBy(arbiterType)
    val enabledMethod = arbiter.methods.singleOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) &&
            !AccessFlags.ABSTRACT.isSet(it.accessFlags) &&
            it.returnType == "Z" &&
            it.parameterTypes.isEmpty()
    } ?: throw PatchException("Disable telemetry: could not find Crashlytics collection switch in $arbiterType")
    enabledMethod.addInstructions(
        0,
        """
            const/4 v0, 0x0
            return v0
        """,
    )

    // 2. FirebaseCrashlytics public entry points -> no-op
    val api = mutableClassDefBy(CRASHLYTICS_API)
    for (m in api.methods) {
        if (AccessFlags.STATIC.isSet(m.accessFlags)) continue
        if (m.name in CRASHLYTICS_SILENCED && m.returnType == "V") {
            m.addInstructions(0, "return-void")
        }
    }

    // 3. Crashlytics NDK: prevent libcrashlytics*.so (which uses ptrace) from loading or initializing.
    classDefByOrNull(CRASHLYTICS_NDK_REGISTRAR)?.let { mutableClassDefBy(it) }?.methods?.singleOrNull {
        it.name == "getComponents" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/util/List;"
    }?.addInstructions(
        0,
        """
            invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
            move-result-object v0
            return-object v0
        """,
    )

    classDefByOrNull(CRASHLYTICS_NDK)?.let { mutableClassDefBy(it) }?.methods?.forEach { m ->
        when {
            (m.name == "prepareNativeSession" || m.name == "installSignalHandler") && m.returnType == "V" ->
                m.addInstructions(0, "return-void")
            (m.name == "hasCrashDataForCurrentSession" || m.name == "hasCrashDataForSession") && m.returnType == "Z" ->
                m.addInstructions(0, "const/4 v0, 0x0\nreturn v0")
        }
    }

    classDefByOrNull(CRASHLYTICS_JNI_API)?.let { mutableClassDefBy(it) }?.let { jni ->
        jni.methods.singleOrNull { it.name == "<clinit>" }?.let { clinit ->
            val impl = clinit.implementation ?: return@let
            for (idx in impl.instructions.indices) {
                val ref = (impl.instructions[idx] as? ReferenceInstruction)?.reference as? MethodReference
                if (ref?.definingClass == "Ljava/lang/System;" && ref.name == "loadLibrary") {
                    clinit.replaceInstruction(idx, "nop")
                }
            }
        }
        jni.methods.filter {
            !AccessFlags.STATIC.isSet(it.accessFlags) &&
                !AccessFlags.NATIVE.isSet(it.accessFlags) &&
                it.returnType == "Z" &&
                it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;", "Landroid/content/res/AssetManager;")
        }.forEach { m ->
            m.addInstructions(0, "const/4 v0, 0x0\nreturn v0")
        }
    }
}

private fun BytecodePatchContext.patchFirebaseAnalytics() {
    val hits = ArrayList<Pair<String, String>>()
    classDefForEach { cls ->
        for (m in cls.methods) {
            if (AccessFlags.STATIC.isSet(m.accessFlags)) continue
            if (m.returnType != "Z" || m.parameterTypes.isNotEmpty()) continue
            if ("firebase_analytics_collection_deactivated" in methodStrings(m)) {
                hits += cls.type to m.name
            }
        }
    }
    val (clsType, deactivatedName) = hits.singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 measurement deactivated method, found $hits")

    val cls = mutableClassDefBy(clsType)
    val deactivated = cls.methods.single { it.name == deactivatedName && it.parameterTypes.isEmpty() && it.returnType == "Z" }
    val readerRefs = deactivated.implementation?.instructions
        ?.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        ?.filter {
            it.definingClass == clsType &&
                it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;") &&
                it.returnType == "Ljava/lang/Boolean;"
        }
        ?.map { it.name }
        ?.distinct()
        .orEmpty()
    val flagReaderName = readerRefs.singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 measurement flag reader in $clsType, found $readerRefs")

    deactivated.addInstructions(
        0,
        """
            const/4 v0, 0x1
            return v0
        """,
    )

    val flagReader = cls.methods.single {
        it.name == flagReaderName &&
            it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;") &&
            it.returnType == "Ljava/lang/Boolean;"
    }
    flagReader.addInstructions(
        0,
        """
            invoke-static/range { p1 .. p1 }, $TELEMETRY_HOOKS->overrideMeasurementFlag(Ljava/lang/String;)Ljava/lang/Boolean;
            move-result-object v0
            if-eqz v0, :use_orig_flag
            return-object v0
            :use_orig_flag
            nop
        """,
    )
}

private fun BytecodePatchContext.patchAdvertisingId() {
    val client = mutableClassDefBy(ADVERTISING_ID_CLIENT)
    val zeroInfoSmali =
        """
            const-class v0, $ADVERTISING_ID_INFO
            invoke-static { v0 }, $TELEMETRY_HOOKS->zeroAdvertisingIdInfo(Ljava/lang/Class;)Ljava/lang/Object;
            move-result-object v0
            check-cast v0, $ADVERTISING_ID_INFO
            return-object v0
        """
    client.methods.singleOrNull {
        it.name == "getAdvertisingIdInfo" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;")
    }?.addInstructions(0, zeroInfoSmali)
        ?: throw PatchException("Disable telemetry: missing AdvertisingIdClient.getAdvertisingIdInfo")

    client.methods.singleOrNull {
        it.name == "getInfo" && it.parameterTypes.isEmpty()
    }?.addInstructions(0, zeroInfoSmali)
        ?: throw PatchException("Disable telemetry: missing AdvertisingIdClient.getInfo")

    client.methods.singleOrNull {
        it.name == "start" && it.parameterTypes.isEmpty() && it.returnType == "V"
    }?.addInstructions(0, "return-void")
}

private fun BytecodePatchContext.patchAnalyticsDatabase() {
    val analyticsDbClass = classDefBy(ANALYTICS_DB)
    val roomDatabaseType = analyticsDbClass.superclass
        ?: throw PatchException("Disable telemetry: $ANALYTICS_DB has no superclass")

    val adapterBases = LinkedHashSet<String>()
    classDefForEach { cls ->
        val matches = cls.methods.any { m ->
            methodStrings(m).any { it.startsWith("INSERT OR ABORT INTO `events` (") }
        }
        if (matches && cls.superclass != null) {
            adapterBases += cls.superclass!!
        }
    }
    val adapterBaseType = adapterBases.singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 Room insert adapter base, found $adapterBases")

    val dbField = findDatabaseField(adapterBaseType, roomDatabaseType)
        ?: throw PatchException("Disable telemetry: could not find RoomDatabase field ($roomDatabaseType) on $adapterBaseType")

    val adapterBase = mutableClassDefBy(adapterBaseType)
    var patched = 0
    for (m in adapterBase.methods) {
        if (AccessFlags.STATIC.isSet(m.accessFlags) ||
            AccessFlags.ABSTRACT.isSet(m.accessFlags) ||
            AccessFlags.SYNTHETIC.isSet(m.accessFlags)
        ) {
            continue
        }
        if (m.parameterTypes.size != 1 || m.parameterTypes[0].toString() !in INSERT_ENTITY_PARAMS) continue
        val skipReturn = when (m.returnType) {
            "V" -> "return-void"
            "J" -> "const-wide/16 v0, -0x1\nreturn-wide v0"
            "[J" -> "const/4 v0, 0x0\nnew-array v0, v0, [J\nreturn-object v0"
            "[Ljava/lang/Long;" -> "const/4 v0, 0x0\nnew-array v0, v0, [Ljava/lang/Long;\nreturn-object v0"
            "Ljava/util/List;" -> "new-instance v0, Ljava/util/ArrayList;\ninvoke-direct { v0 }, Ljava/util/ArrayList;-><init>()V\nreturn-object v0"
            else -> continue
        }
        m.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                iget-object v0, v0, ${dbField.definingClass}->${dbField.name}:${dbField.type}
                instance-of v0, v0, $ANALYTICS_DB
                if-eqz v0, :proceed_insert
                $skipReturn
                :proceed_insert
                nop
            """,
        )
        patched++
    }
    if (patched == 0) {
        throw PatchException("Disable telemetry: patched 0 Room insert methods on $adapterBaseType")
    }
}

private fun BytecodePatchContext.findDatabaseField(startType: String, roomDatabaseType: String): FieldReference? {
    var cur: ClassDef? = classDefByOrNull(startType)
    while (cur != null && cur.type != "Ljava/lang/Object;") {
        val hit = cur.instanceFields.firstOrNull { it.type == roomDatabaseType }
        if (hit != null) return hit
        cur = cur.superclass?.let { classDefByOrNull(it) }
    }
    return null
}

private fun BytecodePatchContext.patchAdsTracking() {
    val receiverHits = ArrayList<String>()
    val managerHits = ArrayList<String>()

    classDefForEach { cls ->
        for (m in cls.methods) {
            val strings = methodStrings(m)
            if (m.name == "onReceive" &&
                m.returnType == "V" &&
                m.parameterTypes.map { it.toString() } == listOf("Landroid/content/Context;", "Landroid/content/Intent;") &&
                "com.zing.zalo.ads.receiver.AdsTrackingManager.HitUrls" in strings &&
                "com.zing.zalo.ads.receiver.AdsTrackingManager.SubmitBatch" in strings
            ) {
                receiverHits += cls.type
            }
            if ("Failed to set alarm for retrying to hit URLs" in strings) {
                managerHits += cls.type
            }
        }
    }

    val receiverType = receiverHits.distinct().singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 AdsTrackingReceiver, found $receiverHits")
    mutableClassDefBy(receiverType).methods.single {
        it.name == "onReceive" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;", "Landroid/content/Intent;")
    }.addInstructions(0, "return-void")

    val managerType = managerHits.distinct().singleOrNull()
        ?: throw PatchException("Disable telemetry: expected 1 AdsTrackingManager, found $managerHits")
    val manager = mutableClassDefBy(managerType)

    val record = manager.methods.singleOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.returnType == "V" &&
            it.parameterTypes.map { p -> p.toString() } == listOf(
                "I", "I", "I", "J",
                "Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;", "Ljava/util/ArrayList;",
            )
    } ?: throw PatchException("Disable telemetry: could not locate AdsTrackingManager record method")
    record.addInstructions(0, "return-void")

    val enqueue = manager.methods.singleOrNull { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) &&
            m.returnType == "V" &&
            m.parameterTypes.size == 1 &&
            !m.parameterTypes[0].toString().startsWith("Ljava/") &&
            m.implementation?.instructions?.any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.name == "execute" && ref.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/Runnable;")
            } == true
    } ?: throw PatchException("Disable telemetry: could not locate AdsTrackingManager enqueue method")
    enqueue.addInstructions(0, "return-void")
}

private fun methodStrings(method: com.android.tools.smali.dexlib2.iface.Method): Set<String> {
    val insns = method.implementation?.instructions ?: return emptySet()
    val out = HashSet<String>()
    for (insn in insns) {
        val ref = (insn as? ReferenceInstruction)?.reference as? StringReference
        if (ref != null) out += ref.string
    }
    return out
}
