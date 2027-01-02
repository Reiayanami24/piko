/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.searchtab

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.models.requireBridge
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.EXTENSION_PACKAGE
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val SEARCH_TAB_DESCRIPTOR = "$EXTENSION_PACKAGE/misc/SearchTabScroll;"
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val LIST_DESCRIPTOR = "Ljava/util/List;"

private object ReselectedEventFingerprint : Fingerprint(
    name = "toString",
    parameters = emptyList(),
    filters = listOf(string("BottomTabReselectedEvent(tabType=")),
)

private object ScrollToTopEventFingerprint : Fingerprint(
    name = "toString",
    parameters = emptyList(),
    filters = listOf(string("RequestScrollToTop")),
)

/** Opens the search screen when the search tab is pressed while it is open already. */
private object ExploreReselectFingerprint : Fingerprint(
    name = "emit",
    returnType = OBJECT_DESCRIPTOR,
    filters = listOf(string("search_features_focus_in_place_enabled")),
)

@Suppress("unused")
val searchTabScrollPatch =
    patch(
        name = "NewX: Search button scrolls to top",
        description = "Pressing the search button again scrolls the page to the top, like the other tabs, " +
            "instead of opening the search field. Toggle in Piko settings (Navigation).",
        default = true,
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXToggle(
            id = "newx.navigation.search_tab_scroll",
            category = Categories.NAVIGATION,
            strings = settingStrings("piko_newx_search_tab_scroll_title", summary = "piko_newx_search_tab_scroll_summary"),
            order = 410,
            defaultValue = true,
        )

        execute {
            fun type(name: String, fingerprint: Fingerprint) =
                requireExactlyOne("NewX $name", fingerprint.matchAllOrNull().orEmpty().map { it.originalClassDef.type }.distinct())

            val reselected = type("tab reselection event", ReselectedEventFingerprint)
            val scrollToTop = type("scroll to top event", ScrollToTopEventFingerprint)
            val page = resolvePageAccess(scrollToTop)

            val match = requireExactlyOne("NewX search tab reselection", ExploreReselectFingerprint.matchAllOrNull().orEmpty())
            val method = match.method
            val code = method.instructions.toList()
            val eventIndex =
                requireExactlyOne(
                    "NewX search tab event",
                    code.indices.filter {
                        code[it].opcode == Opcode.CHECK_CAST && code[it].getReference<TypeReference>()?.type == reselected
                    },
                )
            // The component is read from a field of the collector, and everything is returned with Unit.
            val componentIndex =
                code.indices.lastOrNull {
                    it < eventIndex && code[it].opcode == Opcode.IGET_OBJECT &&
                        code[it].getReference<FieldReference>()?.definingClass == match.originalClassDef.type
                } ?: throw PatchException("NewX search tab component not found")
            val component = (code[componentIndex] as TwoRegisterInstruction).registerA
            val componentType = code[componentIndex].getReference<FieldReference>()!!.type
            val unit =
                code.drop(eventIndex).firstOrNull { it.opcode == Opcode.RETURN_OBJECT }
                    ?.let { (it as OneRegisterInstruction).registerA }
                    ?: throw PatchException("NewX search tab result not found")
            // The event itself is not used. Its register gets the next value, so it is free here.
            val free = (code[eventIndex] as OneRegisterInstruction).registerA
            val next = code[eventIndex + 1]
            if (next !is TwoRegisterInstruction || next.registerA != free || next.registerB == free || free == component) {
                throw PatchException("NewX search tab has no free register")
            }
            if (maxOf(free, component) > 15) throw PatchException("NewX search tab registers are out of range")

            installBridges(componentType, page, scrollToTop)
            method.addInstructionsWithLabels(
                eventIndex + 1,
                """
                    invoke-static { v$component }, $SEARCH_TAB_DESCRIPTOR->scroll($OBJECT_DESCRIPTOR)Z
                    move-result v$free
                    if-eqz v$free, :search
                    return-object v$unit
                """,
                ExternalLabel("search", method.getInstruction(eventIndex + 1)),
            )
        }
    }

/** How X reaches the open page of a tab with several pages. */
private class PageAccess(
    val value: MethodReference,
    val valueType: String,
    val pages: FieldReference,
    val selected: FieldReference,
    val instance: MethodReference,
    val timelineType: String,
    val send: MethodReference,
    val event: FieldReference,
)

/**
 * The notifications tab scrolls to the top when it is pressed again. Its method shows how the open
 * page is read and how the event is sent, so no obfuscated name has to be known.
 */
private fun resolvePageAccess(scrollToTop: String): PageAccess {
    val candidates =
        Fingerprint(
            returnType = "V",
            parameters = emptyList(),
            custom = { method, classDef ->
                classDef.type.startsWith("Lcom/x/notifications/tab/") && method.sends(scrollToTop)
            },
        ).matchAllOrNull().orEmpty()
    val code = requireExactlyOne("NewX scroll to top of the notifications tab", candidates).originalMethod.implementation!!.instructions.toList()
    val calls = code.mapNotNull { it.getReference<MethodReference>() }
    val fields = code.mapNotNull { it.getReference<FieldReference>() }
    val instanceIndex = calls.indexOfFirst { it.definingClass == LIST_DESCRIPTOR && it.name == "get" } + 1
    val send = calls.last()
    val value = calls.first()
    fun field(type: String) = fields.firstOrNull { it.type == type } ?: throw PatchException("NewX page field $type not found")
    if (instanceIndex == 0 || instanceIndex >= calls.size || send.parameterTypes.size != 1 || value.returnType != OBJECT_DESCRIPTOR) {
        throw PatchException("NewX notifications tab has an unknown structure")
    }
    return PageAccess(
        value, fields.first().type, field(LIST_DESCRIPTOR), field("I"), calls[instanceIndex], send.definingClass, send,
        fields.first { it.definingClass == scrollToTop && it.type == scrollToTop },
    )
}

private fun Method.sends(event: String): Boolean {
    val code = implementation?.instructions?.toList() ?: return false
    return code.any { it.opcode == Opcode.SGET_OBJECT && it.getReference<FieldReference>()?.definingClass == event } &&
        code.any { it.getReference<MethodReference>()?.let { call -> call.definingClass == LIST_DESCRIPTOR && call.name == "get" } == true }
}

private fun installBridges(componentType: String, page: PageAccess, scrollToTop: String) {
    fun instanceFields(type: String) =
        classDefByOrNull(type)?.fields?.filter { it.accessFlags and 0x8 == 0 }.orEmpty()

    // The search tab holds a component that has the pages.
    val (outer, inner) =
        requireExactlyOne(
            "NewX pages of the search tab",
            instanceFields(componentType).filter { it.type.startsWith("Lcom/x/") }.flatMap { field ->
                instanceFields(field.type).filter { it.type == page.valueType }.map { field to it }
            },
        )
    val bridge = mutableClassDefBy(SEARCH_TAB_DESCRIPTOR)
    bridge.fill(
        "openPage", OBJECT_DESCRIPTOR,
        """
            check-cast p0, $componentType
            iget-object v0, p0, $componentType->${outer.name}:${outer.type}
            iget-object v0, v0, ${outer.type}->${inner.name}:${inner.type}
            invoke-virtual { v0 }, ${page.value.smali()}
            move-result-object v0
            check-cast v0, ${page.pages.definingClass}
            iget-object v1, v0, ${page.pages.definingClass}->${page.pages.name}:$LIST_DESCRIPTOR
            iget v0, v0, ${page.selected.definingClass}->${page.selected.name}:I
            invoke-interface { v1, v0 }, $LIST_DESCRIPTOR->get(I)$OBJECT_DESCRIPTOR
            move-result-object v0
            check-cast v0, ${page.instance.definingClass}
            invoke-virtual { v0 }, ${page.instance.smali()}
            move-result-object v0
            return-object v0
        """,
    )
    bridge.fill(
        "scrollToTop", "V",
        """
            check-cast p0, ${page.timelineType}
            sget-object v0, $scrollToTop->${page.event.name}:$scrollToTop
            invoke-interface { p0, v0 }, ${page.send.smali()}
            return-void
        """,
    )
}

private fun MethodReference.smali() = "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private fun MutableClass.fill(name: String, returnType: String, smali: String) {
    val placeholder = requireBridge(name, OBJECT_DESCRIPTOR, returnType)
    val method = placeholder.cloneMutable(additionalRegisters = 2)
    methods.remove(placeholder)
    methods.add(method)
    val implementation = method.implementation ?: throw PatchException("NewX bridge $name has no code")
    for (index in implementation.instructions.lastIndex downTo 0) implementation.removeInstruction(index)
    method.addInstructions(0, smali)
}
