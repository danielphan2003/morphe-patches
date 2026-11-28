package app.morphe.patches.tiktok.misc.grapheneos

import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.rawResourcePatch
import app.morphe.patcher.util.getReference
import app.morphe.patches.shared.compat.AppCompatibilities
import app.morphe.util.addInstructions
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SHADOWHOOK_CLASS = "Lcom/bytedance/shadowhook/ShadowHook;"
private const val BYTEHOOK_CLASS = "Lcom/bytedance/android/bytehook/ByteHook;"
private const val VMSDK_MONITOR_CLASS = "Lcom/bytedance/vmsdk/monitor/VmSdkMonitor;"
private const val DEX_FILE_TYPE = "Ldalvik/system/DexFile;"
private const val BYTE_BUFFER_WRAP = "Ljava/nio/ByteBuffer;->wrap([B)Ljava/nio/ByteBuffer;"

private const val R_AARCH64_GLOB_DAT = 1025L
private const val R_AARCH64_JUMP_SLOT = 1026L
private const val PT_LOAD = 1
private const val PF_X = 1

private data class ElfSection(
    val name: String,
    val addr: Long,
    val offset: Long,
    val size: Long,
    val entSize: Long,
)

private data class ElfSegment(
    val type: Int,
    val flags: Int,
    val offset: Long,
    val vaddr: Long,
    val filesz: Long,
    val memsz: Long,
)

private fun parseElf64(bytes: ByteArray): Pair<Map<String, ElfSection>, List<ElfSegment>> {
    if (bytes.size < 64 || bytes[0] != 0x7f.toByte() || bytes[1] != 'E'.code.toByte() ||
        bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
        bytes[4] != 2.toByte() || bytes[5] != 1.toByte()
    ) {
        throw PatchException("GrapheneOS compat: expected a 64-bit little-endian ELF binary")
    }
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val phoff = buf.getLong(32)
    val shoff = buf.getLong(40)
    val phentsize = buf.getShort(54).toInt() and 0xffff
    val phnum = buf.getShort(56).toInt() and 0xffff
    val shentsize = buf.getShort(58).toInt() and 0xffff
    val shnum = buf.getShort(60).toInt() and 0xffff
    val shstrndx = buf.getShort(62).toInt() and 0xffff

    val shstrOff = buf.getLong((shoff + shstrndx.toLong() * shentsize + 24).toInt())
    fun cstr(off: Int): String {
        var end = off
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        return String(bytes, off, end - off, Charsets.UTF_8)
    }

    val sections = linkedMapOf<String, ElfSection>()
    for (i in 0 until shnum) {
        val base = (shoff + i.toLong() * shentsize).toInt()
        val nameOff = buf.getInt(base)
        val addr = buf.getLong(base + 16)
        val offset = buf.getLong(base + 24)
        val size = buf.getLong(base + 32)
        val entSize = buf.getLong(base + 56)
        val name = cstr((shstrOff + nameOff).toInt())
        sections[name] = ElfSection(name, addr, offset, size, entSize)
    }

    val segments = mutableListOf<ElfSegment>()
    for (i in 0 until phnum) {
        val base = (phoff + i.toLong() * phentsize).toInt()
        val type = buf.getInt(base)
        val flags = buf.getInt(base + 4)
        val offset = buf.getLong(base + 8)
        val vaddr = buf.getLong(base + 16)
        val filesz = buf.getLong(base + 32)
        val memsz = buf.getLong(base + 40)
        segments += ElfSegment(type, flags, offset, vaddr, filesz, memsz)
    }
    return sections to segments
}

private fun readElfCString(bytes: ByteArray, offset: Int): String {
    var end = offset
    while (end < bytes.size && bytes[end] != 0.toByte()) end++
    return String(bytes, offset, end - offset, Charsets.UTF_8)
}

private fun findDynSymbols(bytes: ByteArray, sections: Map<String, ElfSection>): Map<String, Triple<Int, Long, Long>> {
    val dynsym = sections[".dynsym"] ?: throw PatchException("GrapheneOS compat: missing .dynsym")
    val dynstr = sections[".dynstr"] ?: throw PatchException("GrapheneOS compat: missing .dynstr")
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val count = (dynsym.size / dynsym.entSize).toInt()
    val result = hashMapOf<String, Triple<Int, Long, Long>>()
    for (i in 0 until count) {
        val off = (dynsym.offset + i.toLong() * dynsym.entSize).toInt()
        val nameOff = buf.getInt(off)
        val value = buf.getLong(off + 8)
        val size = buf.getLong(off + 16)
        val name = readElfCString(bytes, (dynstr.offset + nameOff).toInt())
        if (name.isNotEmpty()) result[name] = Triple(i, value, size)
    }
    return result
}

private fun decodeAdrpPage(pc: Long, insn: Int): Long? {
    if ((insn and 0x9f000000.toInt()) != 0x90000000.toInt()) return null
    val immlo = (insn ushr 29) and 0x3
    val immhi = (insn ushr 5) and 0x7ffff
    var imm = (immhi shl 2) or immlo
    if ((imm and (1 shl 20)) != 0) imm -= (1 shl 21)
    return (pc and -4096L) + (imm.toLong() shl 12)
}

private fun encodeBranch(fromVa: Long, toVa: Long, link: Boolean = false): Int {
    val diff = (toVa - fromVa) shr 2
    if (diff < -(1L shl 25) || diff >= (1L shl 25)) {
        throw PatchException("GrapheneOS compat: branch target out of AArch64 B range")
    }
    val op = if (link) 0x94000000.toInt() else 0x14000000
    return op or (diff.toInt() and 0x03ffffff)
}

private fun decodeBranchTarget(pc: Long, insn: Int): Pair<Long, Boolean>? {
    val op = insn and 0xfc000000.toInt()
    if (op != 0x14000000 && op != 0x94000000.toInt()) return null
    var imm = insn and 0x03ffffff
    if ((imm and (1 shl 25)) != 0) imm -= (1 shl 26)
    return (pc + (imm.toLong() shl 2)) to (op == 0x94000000.toInt())
}

private fun findPltEntryVa(bytes: ByteArray, sections: Map<String, ElfSection>, symName: String): Long {
    val plt = sections[".plt"] ?: throw PatchException("GrapheneOS compat: missing .plt")
    val relaPlt = sections[".rela.plt"] ?: throw PatchException("GrapheneOS compat: missing .rela.plt")
    val syms = findDynSymbols(bytes, sections)
    val (symIdx, _, _) = syms[symName]
        ?: throw PatchException("GrapheneOS compat: missing dynamic symbol $symName")
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    var gotVa: Long? = null
    val relaCount = (relaPlt.size / 24).toInt()
    for (i in 0 until relaCount) {
        val off = (relaPlt.offset + i * 24L).toInt()
        val rOffset = buf.getLong(off)
        val rInfo = buf.getLong(off + 8)
        val rType = rInfo and 0xffffffffL
        val rSym = (rInfo ushr 32).toInt()
        if (rType == R_AARCH64_JUMP_SLOT && rSym == symIdx) {
            gotVa = rOffset
            break
        }
    }
    val targetGot = gotVa
        ?: throw PatchException("GrapheneOS compat: missing R_AARCH64_JUMP_SLOT for $symName")

    val pltEnd = (plt.offset + plt.size).toInt()
    var off = plt.offset.toInt()
    while (off + 8 <= pltEnd) {
        val pc = plt.addr + (off - plt.offset)
        val w0 = buf.getInt(off)
        val w1 = buf.getInt(off + 4)
        val page = decodeAdrpPage(pc, w0)
        if (page != null && (w1 and 0xffc00000.toInt()) == 0xf9400000.toInt()) {
            val imm12 = ((w1 ushr 10) and 0xfff) shl 3
            if (page + imm12 == targetGot) return pc
        }
        off += 4
    }
    throw PatchException("GrapheneOS compat: could not locate $symName@PLT")
}

/**
 * Short-circuits a hook library init function (shadowhook_init or bytehook_init) right after its
 * locked double-check to jump to its existing failure-code label, avoiding execmem syscalls while
 * leaving mutex/status state consistent so subsequent hook calls fail cleanly.
 */
private fun patchHookInitToError(
    bytes: ByteArray,
    libName: String,
    symName: String,
    uninitCmpInsn: Int,
    failMovInsn: Int,
): ByteArray {
    val (sections, _) = parseElf64(bytes)
    val text = sections[".text"] ?: throw PatchException("GrapheneOS compat: $libName missing .text")
    val syms = findDynSymbols(bytes, sections)
    val (_, symVa, symSize) = syms[symName]
        ?: throw PatchException("GrapheneOS compat: $libName missing $symName")
    val out = bytes.copyOf()
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

    val startOff = (text.offset + (symVa - text.addr)).toInt()
    val endOff = startOff + symSize.toInt()

    val failTargets = mutableListOf<Int>()
    val postCheckOffsets = mutableListOf<Int>()
    var off = startOff
    while (off + 8 <= endOff) {
        val w = buf.getInt(off)
        if (w == failMovInsn) {
            failTargets += off
        }
        // CMP w8, #uninit followed by B.NE (already initialized)
        if (w == uninitCmpInsn && (buf.getInt(off + 4) and 0xff00001f.toInt()) == 0x54000001) {
            postCheckOffsets += off + 8
        }
        off += 4
    }
    val failOff = failTargets.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 failure label in $libName $symName, found ${failTargets.size}")
    if (postCheckOffsets.isEmpty()) {
        throw PatchException("GrapheneOS compat: uninit check not found in $libName $symName")
    }
    // Use the last check (the one inside the mutex lock).
    val patchOff = postCheckOffsets.last()
    val patchVa = text.addr + (patchOff - text.offset)
    val failVa = text.addr + (failOff - text.offset)
    buf.putInt(patchOff, encodeBranch(patchVa, failVa))
    return out
}

/**
 * Prevents libjato.so from calling mprotect with both PROT_WRITE and PROT_EXEC (RWX), which
 * triggers GrapheneOS TSEC_FLAG_DENY_EXECMEM, while keeping libjato.so loaded so JNI utilities
 * like DeviceInfoUtils continue working.
 */
private fun patchLibJatoForExecMem(bytes: ByteArray): ByteArray {
    val (sections, _) = parseElf64(bytes)
    val text = sections[".text"] ?: throw PatchException("GrapheneOS compat: libjato.so missing .text")
    val mprotectPltVa = findPltEntryVa(bytes, sections, "mprotect")
    val out = bytes.copyOf()
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

    val textStart = text.offset.toInt()
    val textEnd = (text.offset + text.size).toInt()

    // Find every B/BL mprotect@PLT in .text.
    data class PltCall(val off: Int, val va: Long, val isLink: Boolean)
    val mprotectCalls = mutableListOf<PltCall>()
    var off = textStart
    while (off + 4 <= textEnd) {
        val va = text.addr + (off - text.offset)
        val decoded = decodeBranchTarget(va, buf.getInt(off))
        if (decoded != null && decoded.first == mprotectPltVa) {
            mprotectCalls += PltCall(off, va, decoded.second)
        }
        off += 4
    }
    if (mprotectCalls.isEmpty()) {
        throw PatchException("GrapheneOS compat: no mprotect@PLT callers found in libjato.so")
    }

    // Locate inst_arm64's 11-instruction page-align + tail-call B mprotect@PLT helper (all callers pass prot=7).
    val helperCandidates = mutableListOf<Pair<Int, PltCall>>()
    for (call in mprotectCalls) {
        if (call.isLink) continue
        val helperOff = call.off - 40
        if (helperOff < textStart) continue
        val helperVa = text.addr + (helperOff - text.offset)
        // Entry starts with ADRP x8, ... (loads page size) and ends with B mprotect@PLT at +40.
        if (decodeAdrpPage(helperVa, buf.getInt(helperOff)) == null) continue
        // Confirm at least one caller passes mov w2, #7 (0x528000e2) right before branching here.
        var hasRwxCaller = false
        var scan = textStart
        while (scan + 4 <= textEnd) {
            val scanVa = text.addr + (scan - text.offset)
            val dec = decodeBranchTarget(scanVa, buf.getInt(scan))
            if (dec != null && dec.first == helperVa) {
                for (back in 1..4) {
                    val prev = scan - back * 4
                    if (prev >= textStart && buf.getInt(prev) == 0x528000e2) {
                        hasRwxCaller = true
                        break
                    }
                }
            }
            if (hasRwxCaller) break
            scan += 4
        }
        if (hasRwxCaller) helperCandidates += helperOff to call
    }
    val (helperOff, helperTailCall) = helperCandidates.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 inst_arm64 mprotect helper in libjato.so, found ${helperCandidates.size}")
    val helperVa = text.addr + (helperOff - text.offset)
    val guardOff = helperOff + 8
    val guardVa = helperVa + 8

    // At helperOff (+0):  mov w0, #-1; ret (inst_arm64 always requests RWX -> fail cleanly without syscall).
    // At guardOff  (+8):  tbz w2, #1, +12; tbz w2, #2, +8; b helperVa; b mprotect@PLT
    buf.putInt(helperOff, 0x12800000)                           // mov w0, #-1
    buf.putInt(helperOff + 4, 0xd65f03c0.toInt())               // ret
    buf.putInt(guardOff, 0x36080062)                            // tbz w2, #1, guardVa + 12 (PROT_WRITE)
    buf.putInt(guardOff + 4, 0x36100042)                        // tbz w2, #2, guardVa + 12 (PROT_EXEC)
    buf.putInt(guardOff + 8, encodeBranch(guardVa + 8, helperVa))
    buf.putInt(guardOff + 12, encodeBranch(guardVa + 12, mprotectPltVa))

    // Redirect all other mprotect@PLT callers in libjato.so through the RWX guard.
    for (call in mprotectCalls) {
        if (call.off == helperTailCall.off) continue
        buf.putInt(call.off, encodeBranch(call.va, guardVa, call.isLink))
    }
    return out
}

/**
 * Forces PrimJS's runtime constructors in libquick.so to take the ROS_GC path (mmap-based untagged
 * heap, HEAP_TAG_INNER == 0) instead of RC mode (Scudo malloc with random per-allocation MTE tags),
 * and skips LEPUS_SetRuntimeInfo's GC-to-RC downgrade (JS_ResetRuntimeForEffect).
 */
private fun patchLibQuickForMte(bytes: ByteArray): ByteArray {
    val (sections, _) = parseElf64(bytes)
    val text = sections[".text"] ?: throw PatchException("GrapheneOS compat: libquick.so missing .text")
    val syms = findDynSymbols(bytes, sections)
    val out = bytes.copyOf()
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

    for (symName in listOf("LEPUS_NewRuntime", "LEPUS_NewRuntimeWithMode")) {
        val (_, symVa, symSize) = syms[symName]
            ?: throw PatchException("GrapheneOS compat: libquick.so missing $symName")
        val startOff = (text.offset + (symVa - text.addr)).toInt()
        val endOff = startOff + symSize.toInt()
        val matches = mutableListOf<Pair<Int, Int>>()
        var off = startOff
        while (off + 4 <= endOff) {
            val w = buf.getInt(off)
            // TBNZ w0, #8, +imm14: 0011 0111 0100 00xx xxxx xxxx xxx0 0000
            if ((w and 0xfff8001f.toInt()) == 0x37400000) {
                val imm14 = (w ushr 5) and 0x3fff
                if (imm14 > 0 && (imm14 and 0x2000) == 0) {
                    matches += off to imm14
                }
            }
            off += 4
        }
        val (patchOff, imm14) = matches.singleOrNull()
            ?: throw PatchException("GrapheneOS compat: expected 1 TBNZ w0,#8 in $symName, found ${matches.size}")
        buf.putInt(patchOff, 0x14000000 or imm14)
    }

    // Prevent LEPUS_SetRuntimeInfo from downgrading a GC runtime back to RC via JS_ResetRuntimeForEffect.
    val (_, setInfoVa, setInfoSize) = syms["LEPUS_SetRuntimeInfo"]
        ?: throw PatchException("GrapheneOS compat: libquick.so missing LEPUS_SetRuntimeInfo")
    val resetSym = syms.entries.singleOrNull { it.key.contains("JS_ResetRuntimeForEffect") }?.value
        ?: throw PatchException("GrapheneOS compat: libquick.so missing JS_ResetRuntimeForEffect")
    val resetVa = resetSym.second
    val infoStart = (text.offset + (setInfoVa - text.addr)).toInt()
    val infoEnd = infoStart + setInfoSize.toInt()
    val resetCalls = mutableListOf<Long>()
    var off = infoStart
    while (off + 4 <= infoEnd) {
        val va = text.addr + (off - text.offset)
        val dec = decodeBranchTarget(va, buf.getInt(off))
        if (dec != null && dec.second && dec.first == resetVa) {
            resetCalls += va
        }
        off += 4
    }
    val resetCallVa = resetCalls.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 JS_ResetRuntimeForEffect call in LEPUS_SetRuntimeInfo, found ${resetCalls.size}")
    val gcGuards = mutableListOf<Triple<Int, Long, Long>>()
    off = infoStart
    while (off + 4 <= infoEnd) {
        val va = text.addr + (off - text.offset)
        val w = buf.getInt(off)
        // 32-bit CBZ Wt, target: 0011 0100 imm19 Rt
        if (va < resetCallVa && (w and 0xff000000.toInt()) == 0x34000000) {
            var imm19 = (w ushr 5) and 0x7ffff
            if ((imm19 and (1 shl 18)) != 0) imm19 -= (1 shl 19)
            val targetVa = va + (imm19.toLong() shl 2)
            if (targetVa > resetCallVa) {
                gcGuards += Triple(off, va, targetVa)
            }
        }
        off += 4
    }
    val (guardOff, guardVa, guardTargetVa) = gcGuards.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 GC downgrade guard CBZ in LEPUS_SetRuntimeInfo, found ${gcGuards.size}")
    buf.putInt(guardOff, encodeBranch(guardVa, guardTargetVa))

    return out
}

/**
 * Fixes the single HEAP_TAG_OUTER read in libnapi.so (napi_create_function's callback trampoline)
 * so external C++ pointers (env and callback_data) restore their real hardware MTE tag via LDG
 * instead of stamping the single global HEAP_TAG_OUTER tag, while code pointer cb keeps tag 0.
 */
private fun patchLibNapiForMte(bytes: ByteArray): ByteArray {
    val (sections, segments) = parseElf64(bytes)
    val text = sections[".text"] ?: throw PatchException("GrapheneOS compat: libnapi.so missing .text")
    val plt = sections[".plt"] ?: throw PatchException("GrapheneOS compat: libnapi.so missing .plt")
    val relaDyn = sections[".rela.dyn"] ?: throw PatchException("GrapheneOS compat: libnapi.so missing .rela.dyn")
    val syms = findDynSymbols(bytes, sections)
    val (outerSymIdx, _, _) = syms["HEAP_TAG_OUTER"]
        ?: throw PatchException("GrapheneOS compat: libnapi.so missing HEAP_TAG_OUTER symbol")

    val out = bytes.copyOf()
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

    val gotEntries = mutableListOf<Long>()
    val relaCount = (relaDyn.size / 24).toInt()
    for (i in 0 until relaCount) {
        val off = (relaDyn.offset + i * 24L).toInt()
        val rOffset = buf.getLong(off)
        val rInfo = buf.getLong(off + 8)
        val rType = rInfo and 0xffffffffL
        val rSym = (rInfo ushr 32).toInt()
        if (rType == R_AARCH64_GLOB_DAT && rSym == outerSymIdx) {
            gotEntries += rOffset
        }
    }
    val gotVa = gotEntries.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 HEAP_TAG_OUTER GOT reloc in libnapi.so, found ${gotEntries.size}")

    // Find the single ADRP+LDR loading gotVa, and the following LDR xTag, [xGot].
    data class TagLoad(val ldrTagOff: Int, val tagReg: Int)
    val tagLoads = mutableListOf<TagLoad>()
    var off = text.offset.toInt()
    val textEndOff = (text.offset + text.size).toInt()
    while (off + 4 <= textEndOff) {
        val pc = text.addr + (off - text.offset)
        val w = buf.getInt(off)
        val page = decodeAdrpPage(pc, w)
        if (page != null) {
            val rd = w and 31
            for (k in 1..4) {
                val off2 = off + k * 4
                if (off2 + 4 > textEndOff) break
                val w2 = buf.getInt(off2)
                if ((w2 and 0xffc00000.toInt()) == 0xf9400000.toInt() && ((w2 ushr 5) and 31) == rd) {
                    val imm12 = ((w2 ushr 10) and 0xfff) shl 3
                    if (page + imm12 == gotVa) {
                        val gotReg = w2 and 31
                        for (j in 1..8) {
                            val off3 = off2 + j * 4
                            if (off3 + 4 > textEndOff) break
                            val w3 = buf.getInt(off3)
                            if ((w3 and 0xffc003e0.toInt()) == (0xf9400000.toInt() or (gotReg shl 5))) {
                                tagLoads += TagLoad(off3, w3 and 31)
                                break
                            }
                        }
                    }
                    break
                }
            }
        }
        off += 4
    }
    val tagLoad = tagLoads.singleOrNull()
        ?: throw PatchException("GrapheneOS compat: expected 1 HEAP_TAG_OUTER load in libnapi.so, found ${tagLoads.size}")

    // Find the 3 unshifted ORR instructions combining a masked pointer with xTag (env, cb, callback_data).
    data class OrrSite(val off: Int, val rd: Int, val otherReg: Int)
    val orrs = mutableListOf<OrrSite>()
    for (k in 1..48) {
        val curOff = tagLoad.ldrTagOff + k * 4
        if (curOff + 4 > textEndOff) break
        val w = buf.getInt(curOff)
        // 64-bit ORR (shifted register) with shift=0, N=0: 1010 1010 000m mmmm 0000 00nn nnnd dddd
        if ((w and 0xffe0fc00.toInt()) == 0xaa000000.toInt()) {
            val rd = w and 31
            val rn = (w ushr 5) and 31
            val rm = (w ushr 16) and 31
            if (rn == tagLoad.tagReg && rm != 31) {
                orrs += OrrSite(curOff, rd, rm)
            } else if (rm == tagLoad.tagReg && rn != 31) {
                orrs += OrrSite(curOff, rd, rn)
            }
        }
    }
    if (orrs.size != 3) {
        throw PatchException("GrapheneOS compat: expected 3 HEAP_TAG_OUTER ORR sites in libnapi.so, found ${orrs.size}")
    }

    val envOrr = orrs[0]
    val cbOrr = orrs[1]
    val dataOrr = orrs[2]

    // 1. env: previous insn is AND src, ..., #mask and next insn overwrites src via LDR src, [dst, #0].
    val envPrev = buf.getInt(envOrr.off - 4)
    val envNext = buf.getInt(envOrr.off + 4)
    if ((envPrev and 0xff800000.toInt()) != 0x92000000.toInt() || (envPrev and 31) != envOrr.otherReg) {
        throw PatchException("GrapheneOS compat: unexpected instruction before env ORR in libnapi.so")
    }
    if ((envNext and 0xffc003ff.toInt()) != (0xf9400000.toInt() or (envOrr.rd shl 5) or envOrr.otherReg)) {
        throw PatchException("GrapheneOS compat: unexpected instruction after env ORR in libnapi.so")
    }
    buf.putInt(envOrr.off - 4, (envPrev and 0xffffffe0.toInt()) or envOrr.rd)
    buf.putInt(envOrr.off, 0xd9600000.toInt() or (envOrr.rd shl 5) or envOrr.rd) // LDG dst, [dst]

    // 2. cb (code pointer): MOV dst, src (tag 0).
    buf.putInt(cbOrr.off, 0xaa0003e0.toInt() or (cbOrr.otherReg shl 16) or cbOrr.rd)

    // 3. callback_data (nullable): branch to a 12-byte zero cave between .text and .plt.
    if (dataOrr.rd != dataOrr.otherReg) {
        throw PatchException("GrapheneOS compat: expected in-place ORR for callback_data in libnapi.so")
    }
    val dataReg = dataOrr.rd
    val execSeg = segments.singleOrNull { it.type == PT_LOAD && (it.flags and PF_X) != 0 }
        ?: throw PatchException("GrapheneOS compat: expected 1 executable PT_LOAD in libnapi.so")
    val segFileEnd = (execSeg.offset + execSeg.filesz).toInt()
    val caveStart = (textEndOff + 3) and -4
    val caveEnd = minOf(plt.offset.toInt(), segFileEnd)
    var caveOff = -1
    var probe = caveStart
    while (probe + 12 <= caveEnd) {
        if (buf.getInt(probe) == 0 && buf.getInt(probe + 4) == 0 && buf.getInt(probe + 8) == 0) {
            caveOff = probe
            break
        }
        probe += 4
    }
    if (caveOff < 0) {
        throw PatchException("GrapheneOS compat: no 12-byte zero cave between .text and .plt in libnapi.so")
    }
    val caveVa = text.addr + (caveOff - text.offset)
    val dataOrrVa = text.addr + (dataOrr.off - text.offset)

    // CBZ dataReg, +8; LDG dataReg, [dataReg]; B (dataOrrVa + 4)
    buf.putInt(caveOff, 0xb4000040.toInt() or dataReg)
    buf.putInt(caveOff + 4, 0xd9600000.toInt() or (dataReg shl 5) or dataReg)
    buf.putInt(caveOff + 8, encodeBranch(caveVa + 8, dataOrrVa + 4))
    buf.putInt(dataOrr.off, encodeBranch(dataOrrVa, caveVa))

    return out
}

internal val grapheneOsNativeCompatPatch = rawResourcePatch {
    execute {
        val libQuick = get("lib/arm64-v8a/libquick.so")
        if (!libQuick.isFile) throw PatchException("GrapheneOS compat: missing lib/arm64-v8a/libquick.so")
        libQuick.writeBytes(patchLibQuickForMte(libQuick.readBytes()))

        val libNapi = get("lib/arm64-v8a/libnapi.so")
        if (!libNapi.isFile) throw PatchException("GrapheneOS compat: missing lib/arm64-v8a/libnapi.so")
        libNapi.writeBytes(patchLibNapiForMte(libNapi.readBytes()))

        val libShadowHook = get("lib/arm64-v8a/libshadowhook.so")
        if (!libShadowHook.isFile) throw PatchException("GrapheneOS compat: missing lib/arm64-v8a/libshadowhook.so")
        libShadowHook.writeBytes(
            patchHookInitToError(
                bytes = libShadowHook.readBytes(),
                libName = "libshadowhook.so",
                symName = "shadowhook_init",
                uninitCmpInsn = 0x7100091f, // cmp w8, #2 (SHADOWHOOK_ERRNO_UNINIT)
                failMovInsn = 0x52800188,   // mov w8, #12 (SHADOWHOOK_ERRNO_INIT_TASK)
            ),
        )

        val libByteHook = get("lib/arm64-v8a/libbytehook.so")
        if (!libByteHook.isFile) throw PatchException("GrapheneOS compat: missing lib/arm64-v8a/libbytehook.so")
        libByteHook.writeBytes(
            patchHookInitToError(
                bytes = libByteHook.readBytes(),
                libName = "libbytehook.so",
                symName = "bytehook_init",
                uninitCmpInsn = 0x7100051f, // cmp w8, #1 (BYTEHOOK_STATUS_CODE_UNINIT)
                failMovInsn = 0x52800308,   // mov w8, #24 (BYTEHOOK_STATUS_CODE_INITERR_TASK)
            ),
        )

        val libJato = get("lib/arm64-v8a/libjato.so")
        if (!libJato.isFile) throw PatchException("GrapheneOS compat: missing lib/arm64-v8a/libjato.so")
        libJato.writeBytes(patchLibJatoForExecMem(libJato.readBytes()))
    }
}

@Suppress("unused")
val grapheneOsCompatPatch = bytecodePatch(
    name = "GrapheneOS exploit protection compatibility",
    description = "Fixes Arm MTE crashes in PrimJS (libquick.so/libnapi.so, requires ARMv8.5-A MTE CPU) " +
        "and avoids denied memory dynamic code loading calls (ShadowHook, ByteHook, Jato RWX mprotect, and in-memory DexFile).",
    default = false,
) {
    category("Performance")
    compatibleWith(*AppCompatibilities.tiktokAndSea())
    dependsOn(grapheneOsNativeCompatPatch)

    execute {
        // 1. Short-circuit ShadowHook.init(config) to return init-errno 12 without calling native execmem.
        val shadowHookClass = mutableClassDefBy(SHADOWHOOK_CLASS)
        val shadowInit = shadowHookClass.methods.singleOrNull { m ->
            m.name == "init" && AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.parameterTypes.size == 1 && m.returnType == "I"
        } ?: throw PatchException("GrapheneOS compat: ShadowHook.init(config) not found")
        shadowInit.addInstructions(
            0,
            """
            const/4 v0, 0x1
            sput-boolean v0, $SHADOWHOOK_CLASS->inited:Z
            const/16 v0, 0xc
            sput v0, $SHADOWHOOK_CLASS->initErrno:I
            return v0
            """.trimIndent(),
        )

        // 2. Short-circuit ByteHook.init(config) to return initStatus 24 without calling native execmem.
        val byteHookClass = mutableClassDefBy(BYTEHOOK_CLASS)
        val byteInit = byteHookClass.methods.singleOrNull { m ->
            m.name == "init" && AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.parameterTypes.size == 1 && m.returnType == "I"
        } ?: throw PatchException("GrapheneOS compat: ByteHook.init(config) not found")
        byteInit.addInstructions(
            0,
            """
            const/4 v0, 0x1
            sput-boolean v0, $BYTEHOOK_CLASS->inited:Z
            const/16 v0, 0x18
            sput v0, $BYTEHOOK_CLASS->initStatus:I
            return v0
            """.trimIndent(),
        )

        // 3. Skip in-memory DexFile(ByteBuffer) loading so the caller uses its on-disk DexFile.loadDex fallback.
        val inMemoryHelperClasses = mutableListOf<String>()
        classDefForEach { cls ->
            val hasByteArrayDexCtor = cls.methods.any { m ->
                if (!AccessFlags.STATIC.isSet(m.accessFlags) ||
                    m.parameterTypes.map(CharSequence::toString) != listOf("[B") ||
                    m.returnType != DEX_FILE_TYPE
                ) {
                    return@any false
                }
                val insns = m.implementation?.instructions ?: return@any false
                val usesDexFile = insns.any {
                    it.opcode == Opcode.CONST_CLASS && it.getReference<TypeReference>()?.type == DEX_FILE_TYPE
                }
                val usesByteBufferWrap = insns.any {
                    it.opcode == Opcode.INVOKE_STATIC && it.getReference<MethodReference>()?.toString() == BYTE_BUFFER_WRAP
                }
                val usesGetDeclaredCtor = insns.any {
                    it.opcode == Opcode.CONST_STRING &&
                        it.getReference<StringReference>()?.string == "getDeclaredConstructor"
                }
                usesDexFile && usesByteBufferWrap && usesGetDeclaredCtor
            }
            if (hasByteArrayDexCtor) inMemoryHelperClasses += cls.type
        }
        val inMemoryHelperType = inMemoryHelperClasses.singleOrNull()
            ?: throw PatchException("GrapheneOS compat: expected 1 in-memory DexFile helper class, found ${inMemoryHelperClasses.size}")
        val inMemoryListLoader = mutableClassDefBy(inMemoryHelperType).methods.singleOrNull { m ->
            AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;") &&
                m.returnType == "Ljava/util/List;"
        } ?: throw PatchException("GrapheneOS compat: in-memory DexFile list loader not found in $inMemoryHelperType")
        inMemoryListLoader.addInstructions(
            0,
            """
            invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
            move-result-object v0
            return-object v0
            """.trimIndent(),
        )

        // 4. Force bit 8 (0x100, PrimJS GC mode) in VmSdkMonitor.getSettingsFlag()I.
        val vmSdkMonitor = mutableClassDefBy(VMSDK_MONITOR_CLASS)
        val getSettingsFlag = vmSdkMonitor.methods.singleOrNull { m ->
            m.name == "getSettingsFlag" && AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.parameterTypes.isEmpty() && m.returnType == "I"
        } ?: throw PatchException("GrapheneOS compat: VmSdkMonitor.getSettingsFlag() not found")
        val returnIndices = getSettingsFlag.implementation!!.instructions.withIndex()
            .filter { (_, insn) -> insn.opcode == Opcode.RETURN }
            .map { (idx, _) -> idx }
        if (returnIndices.isEmpty()) {
            throw PatchException("GrapheneOS compat: VmSdkMonitor.getSettingsFlag() has no return instructions")
        }
        for (idx in returnIndices.asReversed()) {
            val reg = getSettingsFlag.getInstruction<OneRegisterInstruction>(idx).registerA
            getSettingsFlag.addInstructions(idx, "or-int/lit16 v$reg, v$reg, 0x100")
        }
    }
}
