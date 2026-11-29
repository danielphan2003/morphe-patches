package app.danielphan2003.patches.zalo.compat

import app.danielphan2003.patches.zalo.shared.Constants.COMPATIBILITY_ZALO
import app.danielphan2003.patches.zalo.shared.Constants.EXTENSION
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.rawResourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SIGNATURE_SPOOF_CLASS = "Lapp/danielphan2003/patches/zalo/SignatureSpoof;"
private const val PACKAGE_MANAGER_CLASS = "Landroid/content/pm/PackageManager;"
private const val PACKAGE_INFO_RETURN = "Landroid/content/pm/PackageInfo;"
private const val PACKAGE_INFO_FLAGS_TYPE = "Landroid/content/pm/PackageManager\$PackageInfoFlags;"

private const val INIT_CONFIG_SYMBOL = "Java_com_zing_zalo_utils_InitializeConfig_initialize"
private const val AARCH64_MOV_W0_0 = 0x52800000
private const val AARCH64_MOV_W0_1 = 0x52800020
private const val AARCH64_RET = 0xD65F03C0.toInt()

private data class ElfSection(val name: String, val vaddr: Long, val offset: Long, val size: Long)
private data class ElfSymbol(val vaddr: Long, val size: Long)

private fun parseElfSections(bytes: ByteArray): Map<String, ElfSection> {
    if (bytes.size < 64 || bytes[0] != 0x7f.toByte() || bytes[1] != 'E'.code.toByte() ||
        bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte() || bytes[4] != 2.toByte()
    ) {
        throw PatchException("Bypass signature check: libnative_utils.so is not a 64-bit ELF")
    }
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val shoff = buf.getLong(40)
    val shentsize = buf.getShort(58).toInt() and 0xffff
    val shnum = buf.getShort(60).toInt() and 0xffff
    val shstrndx = buf.getShort(62).toInt() and 0xffff
    val shstrOff = buf.getLong((shoff + shstrndx.toLong() * shentsize + 24).toInt())
    val shstrSize = buf.getLong((shoff + shstrndx.toLong() * shentsize + 32).toInt())

    fun readStr(strOff: Long, strSize: Long, idx: Int): String {
        val start = (strOff + idx).toInt()
        var end = start
        val limit = (strOff + strSize).toInt().coerceAtMost(bytes.size)
        while (end < limit && bytes[end] != 0.toByte()) end++
        return String(bytes, start, end - start, Charsets.UTF_8)
    }

    val out = LinkedHashMap<String, ElfSection>()
    for (i in 0 until shnum) {
        val base = (shoff + i.toLong() * shentsize).toInt()
        val nameIdx = buf.getInt(base)
        val name = readStr(shstrOff, shstrSize, nameIdx)
        val vaddr = buf.getLong(base + 16)
        val offset = buf.getLong(base + 24)
        val size = buf.getLong(base + 32)
        out[name] = ElfSection(name, vaddr, offset, size)
    }
    return out
}

private fun findDynSymbol(bytes: ByteArray, sections: Map<String, ElfSection>, symName: String): ElfSymbol? {
    val dynsym = sections[".dynsym"] ?: return null
    val dynstr = sections[".dynstr"] ?: return null
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val count = (dynsym.size / 24).toInt()
    for (i in 0 until count) {
        val base = (dynsym.offset + i.toLong() * 24).toInt()
        val nameIdx = buf.getInt(base)
        val start = (dynstr.offset + nameIdx).toInt()
        var end = start
        val limit = (dynstr.offset + dynstr.size).toInt().coerceAtMost(bytes.size)
        while (end < limit && bytes[end] != 0.toByte()) end++
        if (String(bytes, start, end - start, Charsets.UTF_8) == symName) {
            return ElfSymbol(buf.getLong(base + 8), buf.getLong(base + 16))
        }
    }
    return null
}

private fun decodeBlTarget(pc: Long, insn: Int): Long? {
    if ((insn and 0xFC000000.toInt()) != 0x94000000.toInt()) return null
    val imm26 = (insn shl 6) shr 6
    return pc + imm26.toLong() * 4L
}

/**
 * Patches libnative_utils.so so both signature checks (on-disk base.apk verification and JNI
 * PackageManager.signatures verification) report valid while keeping the production release key
 * flag untouched.
 */
private fun patchLibNativeUtils(raw: ByteArray): ByteArray {
    val bytes = raw.copyOf()
    val sections = parseElfSections(bytes)
    val text = sections[".text"]
        ?: throw PatchException("Bypass signature check: libnative_utils.so missing .text")
    val initSym = findDynSymbol(bytes, sections, INIT_CONFIG_SYMBOL)
        ?: throw PatchException("Bypass signature check: libnative_utils.so missing $INIT_CONFIG_SYMBOL")

    val vaddrToOff = text.offset - text.vaddr
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    val startPc = initSym.vaddr
    val endPc = initSym.vaddr + initSym.size
    val matches = ArrayList<Pair<Long, Long>>()

    var pc = startPc
    while (pc + 32 <= endPc) {
        val off = (pc + vaddrToOff).toInt()
        val i0 = buf.getInt(off)
        val i1 = buf.getInt(off + 4)
        val i2 = buf.getInt(off + 8)
        val i3 = buf.getInt(off + 12)

        val apkCheckTarget = decodeBlTarget(pc, i0)
        // bl <checkApkFile>; cbz w0, <ok>; cmp w0, #2; b.ne <tampered>
        if (apkCheckTarget != null &&
            (i1 and 0xFF00001F.toInt()) == 0x34000000 &&
            i2 == 0x7100081F &&
            (i3 and 0xFF00001F.toInt()) == 0x54000001
        ) {
            for (delta in 16..32 step 4) {
                val pmPc = pc + delta
                if (pmPc + 8 > endPc) break
                val pmOff = (pmPc + vaddrToOff).toInt()
                val pmCall = decodeBlTarget(pmPc, buf.getInt(pmOff))
                val tbnz = buf.getInt(pmOff + 4)
                // bl <checkPmSig>; tbnz w0, #0, <ok>
                if (pmCall != null && (tbnz and 0xFFF8001F.toInt()) == 0x37000000) {
                    matches += apkCheckTarget to pmCall
                    break
                }
            }
        }
        pc += 4
    }

    if (matches.size != 1) {
        throw PatchException(
            "Bypass signature check: expected 1 native signature check pair in $INIT_CONFIG_SYMBOL, found ${matches.size}",
        )
    }

    val (checkApkVaddr, checkPmVaddr) = matches.single()
    for (target in listOf(checkApkVaddr, checkPmVaddr)) {
        if (target < text.vaddr || target + 8 > text.vaddr + text.size) {
            throw PatchException("Bypass signature check: target 0x${target.toString(16)} outside .text")
        }
    }

    val checkApkOff = (checkApkVaddr + vaddrToOff).toInt()
    val checkPmOff = (checkPmVaddr + vaddrToOff).toInt()

    // checkApkFile: return 0 (valid APK signature; leaves release key flag at 1).
    buf.putInt(checkApkOff, AARCH64_MOV_W0_0)
    buf.putInt(checkApkOff + 4, AARCH64_RET)

    // checkPmSig: return 1 (valid PackageManager signature; leaves release key flag at 1).
    buf.putInt(checkPmOff, AARCH64_MOV_W0_1)
    buf.putInt(checkPmOff + 4, AARCH64_RET)

    return bytes
}

internal val nativeSignatureBypassPatch = rawResourcePatch {
    execute {
        val lib = get("lib/arm64-v8a/libnative_utils.so")
        if (!lib.isFile) {
            throw PatchException("Bypass signature check: missing lib/arm64-v8a/libnative_utils.so")
        }
        lib.writeBytes(patchLibNativeUtils(lib.readBytes()))
    }
}

@Suppress("unused")
val bypassSignatureCheckPatch = bytecodePatch(
    name = "Bypass signature check",
    description = "Statically patches Zalo's native signature checks in libnative_utils.so and spoofs " +
        "PackageManager.getPackageInfo signatures for com.zing.zalo so re-signed builds work without " +
        "LSPatch, dynamic code loading via memory, or native code debugging.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_ZALO)
    dependsOn(nativeSignatureBypassPatch)
    extendWith(EXTENSION)

    execute {
        var rewritten = 0
        val classesToRewrite = ArrayList<String>()

        classDefForEach { cls ->
            if (cls.type.startsWith("Lapp/danielphan2003/patches/zalo/")) return@classDefForEach
            val hasCall = cls.methods.any { method ->
                method.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    ref != null && isTargetGetPackageInfo(ref)
                } == true
            }
            if (hasCall) classesToRewrite += cls.type
        }

        for (type in classesToRewrite) {
            val mutableCls = mutableClassDefBy(type)
            for (method in mutableCls.methods) {
                val impl = method.implementation ?: continue
                val instructions = impl.instructions
                for (index in instructions.indices) {
                    val insn = instructions[index]
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                    if (!isTargetGetPackageInfo(ref)) continue
                    val flagType = ref.parameterTypes[1].toString()
                    val targetSig =
                        "$SIGNATURE_SPOOF_CLASS->getPackageInfo($PACKAGE_MANAGER_CLASS" +
                            "Ljava/lang/String;$flagType)$PACKAGE_INFO_RETURN"
                    when (insn.opcode) {
                        Opcode.INVOKE_VIRTUAL -> {
                            val five = insn as FiveRegisterInstruction
                            method.replaceInstruction(
                                index,
                                "invoke-static { v${five.registerC}, v${five.registerD}, v${five.registerE} }, $targetSig",
                            )
                            rewritten++
                        }

                        Opcode.INVOKE_VIRTUAL_RANGE -> {
                            val range = insn as RegisterRangeInstruction
                            val endReg = range.startRegister + range.registerCount - 1
                            method.replaceInstruction(
                                index,
                                "invoke-static/range { v${range.startRegister} .. v$endReg }, $targetSig",
                            )
                            rewritten++
                        }

                        else -> Unit
                    }
                }
            }
        }

        if (rewritten == 0) {
            throw PatchException("Bypass signature check: found no PackageManager.getPackageInfo calls to rewrite")
        }
    }
}

private fun isTargetGetPackageInfo(ref: MethodReference): Boolean =
    ref.definingClass == PACKAGE_MANAGER_CLASS &&
        ref.name == "getPackageInfo" &&
        ref.returnType == PACKAGE_INFO_RETURN &&
        ref.parameterTypes.size == 2 &&
        ref.parameterTypes[0].toString() == "Ljava/lang/String;" &&
        (ref.parameterTypes[1].toString() == "I" || ref.parameterTypes[1].toString() == PACKAGE_INFO_FLAGS_TYPE)
