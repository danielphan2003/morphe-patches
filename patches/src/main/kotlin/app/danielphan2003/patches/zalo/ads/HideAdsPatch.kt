package app.danielphan2003.patches.zalo.ads

import app.danielphan2003.patches.zalo.shared.Constants.COMPATIBILITY_ZALO
import app.danielphan2003.patches.zalo.shared.Constants.EXTENSION
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val AD_VIEWS = "Lapp/danielphan2003/patches/zalo/AdViews;"
private const val AD_HOOKS = "Lapp/danielphan2003/patches/zalo/AdHooks;"

private const val FEED_ZINSTANT_VIEW =
    "Lcom/zing/zalo/social/presentation/timeline/components/ads/FeedItemZInstantAds;"
private const val CHAT_AD_VIEW = "Lcom/zing/zalo/ui/widget/ZinstantAdItemView;"
private const val COMPLEX_ADS = "Lcom/zing/zalo/shortvideo/domain/entity/ads/ComplexAds;"

private val VIDEO_AD_VIEWS = listOf(
    "Lcom/zing/zalo/shortvideo/ui/ads/outstream/OutstreamAdsLayout;",
    "Lcom/zing/zalo/shortvideo/ui/component/rv/item/AdsNativeLayout;",
    "Lcom/zing/zalo/shortvideo/ui/component/rv/item/AdsTemplateLayout;",
)

private val ADTIMA_CLASSES = listOf(
    "Lcom/adtima/ads/ZAdsNative;",
    "Lcom/adtima/ads/ZAdsBundle;",
    "Lcom/adtima/ads/ZAdsBanner;",
    "Lcom/adtima/ads/ZAdsInterstitial;",
    "Lcom/adtima/ads/ZAdsIncentivized;",
    "Lcom/adtima/ads/ZAdsVideo;",
    "Lcom/adtima/ads/ZAdsAudio;",
    "Lcom/adtima/ads/ZAdsVideoSuite;",
    "Lcom/adtima/ads/videoroll/ZAdsVideoRoll;",
    "Lcom/adtima/ads/videoroll/ZAdsVideoRollOne;",
)
private val ADTIMA_ENTRY_POINTS = setOf("loadAds", "preloadAds")

private const val STORY_ADS_KEY = "social@story@story_ads@enable"
private const val COMMUNITY_ADS_KEY = "community.community_ads.enable"

@Suppress("unused")
val hideAdsPatch = bytecodePatch(
    name = "Hide ads",
    description = "Drops sponsored items from the feed, hides Zinstant ad cards in the feed and Messages tab, " +
        "turns off story and community ad slots, removes Zalo Video ads, and silences the bundled Adtima ad SDK.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_ZALO)
    extendWith(EXTENSION)

    execute {
        patchFeedPreCheck()
        patchFeedZinstantCard()
        patchChatListAds()
        patchAdSlotConfig()
        patchShortVideoAds()
        patchAdtimaRequests()
    }
}

private fun BytecodePatchContext.patchFeedPreCheck() {
    val hits = ArrayList<Pair<String, String>>()
    classDefForEach { cls ->
        for (m in cls.methods) {
            if (!AccessFlags.STATIC.isSet(m.accessFlags)) continue
            if (m.returnType != "Z" || m.parameterTypes.size != 1 || m.parameterTypes[0].toString() != "Lorg/json/JSONObject;") {
                continue
            }
            val insns = m.implementation?.instructions ?: continue
            var hasPreCheck = false
            var hasJsonArrayGet = false
            for (insn in insns) {
                val ref = (insn as? ReferenceInstruction)?.reference ?: continue
                if (ref is StringReference && ref.string == "pre_check") hasPreCheck = true
                if (ref is MethodReference &&
                    ref.definingClass == "Lorg/json/JSONArray;" &&
                    ref.name == "get" &&
                    ref.parameterTypes.map { it.toString() } == listOf("I") &&
                    ref.returnType == "Ljava/lang/Object;"
                ) {
                    hasJsonArrayGet = true
                }
            }
            if (hasPreCheck && hasJsonArrayGet) {
                hits += cls.type to m.name
            }
        }
    }
    val (clsType, methodName) = hits.singleOrNull()
        ?: throw PatchException("Hide ads: expected 1 feed pre-check method, found ${hits.size}: $hits")

    val method = mutableClassDefBy(clsType).methods.single {
        it.name == methodName &&
            AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.parameterTypes.map { p -> p.toString() } == listOf("Lorg/json/JSONObject;") &&
            it.returnType == "Z"
    }
    val impl = method.implementation ?: throw PatchException("Hide ads: feed pre-check has no code")
    val returnIndices = impl.instructions.withIndex()
        .filter { (_, insn) -> insn.opcode == Opcode.RETURN }
        .map { it.index }
        .reversed()
    if (returnIndices.isEmpty()) {
        throw PatchException("Hide ads: feed pre-check has no return instruction")
    }
    for (idx in returnIndices) {
        val reg = (impl.instructions[idx] as OneRegisterInstruction).registerA
        method.addInstructions(
            idx,
            """
                invoke-static { v$reg, p0 }, $AD_HOOKS->keepFeedItem(ZLorg/json/JSONObject;)Z
                move-result v$reg
            """,
        )
    }
}

private fun BytecodePatchContext.patchFeedZinstantCard() {
    val cls = mutableClassDefBy(FEED_ZINSTANT_VIEW)
    hookConstructors(cls) {
        "invoke-static/range { p0 .. p0 }, $AD_VIEWS->hide(Landroid/view/View;)V"
    }
    val heightMethods = cls.methods.filter {
        it.name == "getZInstantLayoutHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
    }
    for (m in heightMethods) {
        m.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """,
        )
    }
}

private fun BytecodePatchContext.patchChatListAds() {
    val cls = mutableClassDefBy(CHAT_AD_VIEW)
    hookConstructors(cls) {
        "invoke-static/range { p0 .. p0 }, $AD_VIEWS->hide(Landroid/view/View;)V"
    }
    val bind = cls.methods.singleOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.name != "<init>" &&
            it.returnType == "V" &&
            it.parameterTypes.size == 3 &&
            it.parameterTypes[2].toString() == "Z"
    } ?: throw PatchException("Hide ads: could not uniquely locate ZinstantAdItemView bind method")

    bind.addInstructions(
        0,
        """
            invoke-static/range { p0 .. p0 }, $AD_VIEWS->hide(Landroid/view/View;)V
            return-void
        """,
    )
}

private fun BytecodePatchContext.patchAdSlotConfig() {
    val storyCalls = LinkedHashSet<Pair<String, String>>()
    val communityCalls = LinkedHashSet<Pair<String, String>>()

    fun collectConfigGetters(method: Method, out: MutableSet<Pair<String, String>>) {
        val insns = method.implementation?.instructions ?: return
        for (insn in insns) {
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
            if (ref.returnType == "I" && ref.parameterTypes.map { it.toString() } == listOf("Ljava/lang/String;", "I")) {
                out += ref.definingClass to ref.name
            }
        }
    }

    classDefForEach { cls ->
        for (m in cls.methods) {
            val insns = m.implementation?.instructions ?: continue
            var hasStory = false
            var hasCommunity = false
            for (insn in insns) {
                val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string ?: continue
                if (s == STORY_ADS_KEY) hasStory = true
                if (s == COMMUNITY_ADS_KEY) hasCommunity = true
            }
            if (hasStory) collectConfigGetters(m, storyCalls)
            if (hasCommunity) collectConfigGetters(m, communityCalls)
        }
    }

    val shared = (storyCalls intersect communityCalls).toList()
    val (clsType, methodName) = shared.singleOrNull()
        ?: throw PatchException("Hide ads: expected 1 shared ad slot config getter, found $shared")

    val getter = mutableClassDefBy(clsType).methods.single {
        AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.name == methodName &&
            it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;", "I") &&
            it.returnType == "I"
    }
    getter.addInstructions(
        0,
        """
            invoke-static/range { p0 .. p0 }, $AD_HOOKS->isBlockedAdSlotKey(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :allow_config
            const/4 v0, 0x0
            return v0
            :allow_config
            nop
        """,
    )
}

private fun BytecodePatchContext.patchShortVideoAds() {
    val complexAds = mutableClassDefBy(COMPLEX_ADS)
    hookConstructors(complexAds) {
        "invoke-static/range { p0 .. p0 }, $AD_HOOKS->emptyNestedLists(Ljava/lang/Object;)V"
    }
    for (viewType in VIDEO_AD_VIEWS) {
        val viewCls = mutableClassDefBy(viewType)
        hookConstructors(viewCls) {
            "invoke-static/range { p0 .. p0 }, $AD_VIEWS->hide(Landroid/view/View;)V"
        }
    }
}

private fun BytecodePatchContext.patchAdtimaRequests() {
    var blocked = 0
    for (type in ADTIMA_CLASSES) {
        val cls = classDefByOrNull(type)?.let { mutableClassDefBy(it) } ?: continue
        for (m in cls.methods) {
            if (m.name in ADTIMA_ENTRY_POINTS &&
                m.returnType == "V" &&
                !AccessFlags.ABSTRACT.isSet(m.accessFlags) &&
                m.implementation != null
            ) {
                m.addInstructions(0, "return-void")
                blocked++
            }
        }
    }
    if (blocked == 0) {
        throw PatchException("Hide ads: found no Adtima load entry points")
    }
}

private fun hookConstructors(cls: MutableClass, smali: (MutableMethod) -> String) {
    var hooked = 0
    for (m in cls.methods) {
        if (m.name != "<init>") continue
        val impl = m.implementation ?: continue
        val returns = impl.instructions.withIndex()
            .filter { (_, insn) -> insn.opcode == Opcode.RETURN_VOID }
            .map { it.index }
            .reversed()
        for (idx in returns) {
            m.addInstructions(idx, smali(m))
        }
        if (returns.isNotEmpty()) hooked++
    }
    if (hooked == 0) {
        throw PatchException("Hide ads: no constructors hooked on ${cls.type}")
    }
}
