package app.danielphan2003.patches.zalo.recall

import app.danielphan2003.patches.zalo.shared.Constants.COMPATIBILITY_ZALO
import app.danielphan2003.patches.zalo.shared.Constants.EXTENSION
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val RECALL_HOOKS = "Lapp/danielphan2003/patches/zalo/RecallHooks;"
private const val MAIN_APPLICATION = "Lcom/zing/zalo/MainApplication;"
private const val CORE_UTILITY = "Lcom/zing/zalocore/CoreUtility;"

@Suppress("unused")
val keepRecalledMessagesPatch = bytecodePatch(
    name = "Keep recalled messages",
    description = "Prevents incoming message recalls from wiping message text, stores recalled text locally " +
        "(compatible with zalo-xposed's recalled.tsv), and prefixes recalled messages with a label.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_ZALO)
    extendWith(EXTENSION)

    execute {
        val dbWrite = findRecallDbWrite()
        val messageType = dbWrite.parameterTypes[0].toString()
        val textFieldName = findMessageTextField(messageType)
        val idFieldName = findMessageIdField(messageType)
        val isMineMethodName = findMessageIsMineMethod(messageType)
        val (applyClsType, applyMethodName, applyParamType) = findRecallApply(dbWrite)
        val (buildClsType, buildMethodName) = findMessageBuilder(messageType)

        // Initialize RecallHooks dataDir in MainApplication.attachBaseContext (uses 0 locals)
        // and configure resolved target metadata in MainApplication.onCreate (has plenty of locals).
        val appCls = mutableClassDefBy(MAIN_APPLICATION)
        val attach = appCls.methods.singleOrNull {
            it.name == "attachBaseContext" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;")
        } ?: throw PatchException("Keep recalled messages: missing MainApplication.attachBaseContext")
        attach.addInstructions(
            0,
            "invoke-static/range { p1 .. p1 }, $RECALL_HOOKS->init(Landroid/content/Context;)V",
        )

        val onCreate = appCls.methods.singleOrNull {
            it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("Keep recalled messages: missing MainApplication.onCreate")
        onCreate.addInstructions(
            0,
            """
                const-class v0, $messageType
                const-string v1, "$textFieldName"
                const-string v2, "$idFieldName"
                const-string v3, "$isMineMethodName"
                invoke-static { v0, v1, v2, v3 }, $RECALL_HOOKS->configure(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V
            """,
        )

        // Intercept incoming recall use case: swallow recall for other users' messages.
        val applyMethod = mutableClassDefBy(applyClsType).methods.single {
            !AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.name == applyMethodName &&
                it.returnType == "V" &&
                it.parameterTypes.map { p -> p.toString() } == listOf(applyParamType)
        }
        applyMethod.addInstructions(
            0,
            """
                invoke-static/range { p1 .. p1 }, $RECALL_HOOKS->handleRecall(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :proceed_recall
                return-void
                :proceed_recall
                nop
            """,
        )

        // Mark recalled messages again whenever Zalo rebuilds them from storage.
        val buildMethod = mutableClassDefBy(buildClsType).methods.single {
            !AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.name == buildMethodName &&
                it.parameterTypes.isEmpty() &&
                it.returnType == messageType
        }
        val buildImpl = buildMethod.implementation
            ?: throw PatchException("Keep recalled messages: message builder has no code")
        val returnIndices = buildImpl.instructions.withIndex()
            .filter { (_, insn) -> insn.opcode == Opcode.RETURN_OBJECT }
            .map { it.index }
            .reversed()
        if (returnIndices.isEmpty()) {
            throw PatchException("Keep recalled messages: message builder has no return-object")
        }
        for (idx in returnIndices) {
            val reg = (buildImpl.instructions[idx] as OneRegisterInstruction).registerA
            buildMethod.addInstructions(
                idx,
                "invoke-static/range { v$reg .. v$reg }, $RECALL_HOOKS->onMessageBuilt(Ljava/lang/Object;)V",
            )
        }
    }
}

private fun BytecodePatchContext.findRecallDbWrite(): Method {
    val hits = ArrayList<Method>()
    classDefForEach { cls ->
        for (m in cls.methods) {
            if (AccessFlags.STATIC.isSet(m.accessFlags)) continue
            if (m.returnType != "V" || m.parameterTypes.size != 3) continue
            val insns = m.implementation?.instructions ?: continue
            var hasUndo = false
            var hasForce = false
            for (insn in insns) {
                val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string ?: continue
                if (s == "updateMessageUndo->updateChatMsgAPI") hasUndo = true
                if (s == "isForceUpdateFields=true") hasForce = true
            }
            if (hasUndo && hasForce) hits += m
        }
    }
    return hits.singleOrNull()
        ?: throw PatchException("Keep recalled messages: expected 1 recall DB write method, found ${hits.size}")
}

private fun BytecodePatchContext.findMessageTextField(messageType: String): String {
    val msgCls = classDefBy(messageType)

    // Primary: ChatContent.toString() prints "msg='" immediately followed by reading the text field.
    msgCls.methods.singleOrNull {
        it.name == "toString" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
    }?.implementation?.instructions?.let { insns ->
        var sawMsgLabel = false
        for (insn in insns) {
            val ref = (insn as? ReferenceInstruction)?.reference
            if (ref is StringReference) {
                if (ref.string == "msg='") {
                    sawMsgLabel = true
                } else if (sawMsgLabel) {
                    sawMsgLabel = false
                }
            } else if (sawMsgLabel && insn.opcode == Opcode.IGET_OBJECT && ref is FieldReference &&
                ref.definingClass == messageType && ref.type == "Ljava/lang/String;"
            ) {
                return ref.name
            }
        }
    }

    // Fallback: Kotlin null-check assertion string "getMessage(...)" after calling the text getter.
    val counts = LinkedHashMap<String, Int>()
    classDefForEach { cls ->
        for (m in cls.methods) {
            val insns = m.implementation?.instructions ?: continue
            val getMsgRegs = HashSet<Int>()
            var lastInvoke: MethodReference? = null
            var lastInvokeAt = -10
            var resultReg = -1
            var resultMethod: MethodReference? = null
            var resultAt = -10

            for ((idx, insn) in insns.withIndex()) {
                when (insn.opcode) {
                    Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                        val reg = (insn as OneRegisterInstruction).registerA
                        val s = ((insn as ReferenceInstruction).reference as StringReference).string
                        if (s == "getMessage(...)") {
                            getMsgRegs.add(reg)
                        } else {
                            getMsgRegs.remove(reg)
                        }
                    }

                    Opcode.MOVE_RESULT_OBJECT -> {
                        val reg = (insn as OneRegisterInstruction).registerA
                        getMsgRegs.remove(reg)
                        if (lastInvokeAt == idx - 1 && lastInvoke != null) {
                            resultReg = reg
                            resultMethod = lastInvoke
                            resultAt = idx
                        }
                    }

                    Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_SUPER, Opcode.INVOKE_DIRECT,
                    Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE,
                    Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_SUPER_RANGE, Opcode.INVOKE_DIRECT_RANGE,
                    Opcode.INVOKE_STATIC_RANGE, Opcode.INVOKE_INTERFACE_RANGE -> {
                        val ref = (insn as ReferenceInstruction).reference as? MethodReference
                        val (arg0, arg1) = when (insn) {
                            is FiveRegisterInstruction -> {
                                val a0 = if (insn.registerCount >= 1) insn.registerC else -1
                                val a1 = if (insn.registerCount >= 2) insn.registerD else -1
                                a0 to a1
                            }

                            is RegisterRangeInstruction -> {
                                val a0 = if (insn.registerCount >= 1) insn.startRegister else -1
                                val a1 = if (insn.registerCount >= 2) insn.startRegister + 1 else -1
                                a0 to a1
                            }

                            else -> -1 to -1
                        }
                        val rm = resultMethod
                        if (rm != null &&
                            (resultAt == idx - 1 || resultAt == idx - 2) &&
                            arg0 == resultReg &&
                            arg1 in getMsgRegs &&
                            rm.definingClass == messageType &&
                            rm.parameterTypes.isEmpty() &&
                            rm.returnType == "Ljava/lang/String;"
                        ) {
                            counts[rm.name] = (counts[rm.name] ?: 0) + 1
                        }
                        lastInvoke = ref
                        lastInvokeAt = idx
                    }

                    else -> Unit
                }
            }
        }
    }
    val getterName = counts.maxByOrNull { it.value }?.key
        ?: throw PatchException("Keep recalled messages: could not find message text field on $messageType")

    val getter = msgCls.methods.singleOrNull {
        it.name == getterName && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
    } ?: throw PatchException("Keep recalled messages: getter $messageType->$getterName missing")

    val fields = getter.implementation?.instructions
        ?.filter { it.opcode == Opcode.IGET_OBJECT }
        ?.mapNotNull { (it as? ReferenceInstruction)?.reference as? FieldReference }
        ?.filter { it.definingClass == messageType && it.type == "Ljava/lang/String;" }
        ?.map { it.name }
        ?.distinct()
        .orEmpty()
    return fields.singleOrNull()
        ?: throw PatchException("Keep recalled messages: expected 1 text field in $messageType->$getterName, found $fields")
}

private fun BytecodePatchContext.findMessageIdField(messageType: String): String {
    val msgCls = classDefBy(messageType)
    val idFields = msgCls.instanceFields.filter { it.type.endsWith("/MessageId;") }
    return idFields.singleOrNull()?.name
        ?: throw PatchException("Keep recalled messages: expected 1 MessageId field on $messageType, found ${idFields.map { it.name }}")
}

private fun BytecodePatchContext.findMessageIsMineMethod(messageType: String): String {
    val msgCls = classDefBy(messageType)
    val hits = msgCls.methods.filter { m ->
        if (AccessFlags.STATIC.isSet(m.accessFlags)) return@filter false
        if (m.returnType != "Z" || m.parameterTypes.isNotEmpty()) return@filter false
        val insns = m.implementation?.instructions ?: return@filter false
        val invokes = insns.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
            .map { "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }
        val readsCoreUtility = insns.any { insn ->
            insn.opcode == Opcode.SGET_OBJECT &&
                ((insn as? ReferenceInstruction)?.reference as? FieldReference)?.definingClass == CORE_UTILITY
        }
        invokes == listOf("Ljava/lang/String;->equals(Ljava/lang/Object;)Z") && readsCoreUtility
    }
    return hits.singleOrNull()?.name
        ?: throw PatchException("Keep recalled messages: expected 1 isMine method on $messageType, found ${hits.map { it.name }}")
}

private fun BytecodePatchContext.findRecallApply(dbWrite: Method): Triple<String, String, String> {
    val hits = ArrayList<Triple<String, String, String>>()
    classDefForEach { cls ->
        for (m in cls.methods) {
            if (AccessFlags.STATIC.isSet(m.accessFlags)) continue
            if (m.returnType != "V" || m.parameterTypes.size != 1) continue
            val callsDbWrite = m.implementation?.instructions?.any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref != null &&
                    ref.definingClass == dbWrite.definingClass &&
                    ref.name == dbWrite.name &&
                    ref.returnType == dbWrite.returnType &&
                    ref.parameterTypes.map { it.toString() } == dbWrite.parameterTypes.map { it.toString() }
            } == true
            if (callsDbWrite) {
                hits += Triple(cls.type, m.name, m.parameterTypes[0].toString())
            }
        }
    }
    return hits.singleOrNull()
        ?: throw PatchException("Keep recalled messages: expected 1 recall apply method, found $hits")
}

private fun BytecodePatchContext.findMessageBuilder(messageType: String): Pair<String, String> {
    val msgCls = classDefBy(messageType)
    val ctors = msgCls.methods.filter {
        it.name == "<init>" && it.parameterTypes.size == 2 && it.parameterTypes[0].toString() == "I"
    }.map { it.parameterTypes.joinToString("") }.toSet()
    if (ctors.isEmpty()) {
        throw PatchException("Keep recalled messages: no 2-arg (I, ...) constructors on $messageType")
    }
    val hits = ArrayList<Pair<String, String>>()
    classDefForEach { cls ->
        if (cls.type == messageType) return@classDefForEach
        for (m in cls.methods) {
            if (AccessFlags.STATIC.isSet(m.accessFlags)) continue
            if (m.returnType != messageType || m.parameterTypes.isNotEmpty()) continue
            val callsCtor = m.implementation?.instructions?.any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref != null &&
                    ref.definingClass == messageType &&
                    ref.name == "<init>" &&
                    ref.parameterTypes.joinToString("") in ctors
            } == true
            if (callsCtor) hits += cls.type to m.name
        }
    }
    return hits.singleOrNull()
        ?: throw PatchException("Keep recalled messages: expected 1 message builder for $messageType, found $hits")
}
