/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.profilelikes

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_DESCRIPTOR = "Lapp/morphe/extension/newx/profile/ProfileLikesTab;"

/**
 * Restores the Likes tab on the New X profile.
 *
 * New X builds the profile tab list in `com.x.profile.o.emit`, which assembles the visible tabs
 * (Posts, Replies, Highlights, Articles, …) into a `listOfNotNull(...)` but no longer emits the
 * Favorites (Likes) tab — even though the tab type (`com.x.profile.d1.Favorites`), its navigation
 * route (`com.x.navigation.no.Favorites`) and its timeline loader all still exist.
 *
 * Right after the tab list is built, it is passed to {@code ProfileLikesTab.appendIfEnabled(list,
 * userId)} together with the viewed profile's id, which returns a list with a Favorites tab added so
 * the user's own likes show on their profile again. The helper no-ops when the Piko setting is off,
 * when the tab is already present, or on any reflective mismatch, so the tab bar is never broken.
 */
private object ProfileTabsFingerprint : Fingerprint(
    returnType = "Ljava/lang/Object;",
    // Identified by the tab list being built with listOfNotNull and the navigation-route -> tab-type
    // mapper. This pair matches com.x.profile.o.emit exactly once and avoids the
    // obfuscated navigation-route class name, which R8 reshuffles between app versions.
    filters = listOf(
        methodCall(definingClass = "Lkotlin/collections/CollectionsKt;", name = "listOfNotNull"),
    ),
    // R8 moves the mapper into unrelated classes, so it is found by its types.
    custom = { method, _ ->
        method.implementation?.instructions?.any { instruction ->
            instruction.opcode == Opcode.INVOKE_STATIC &&
                instruction.getReference<MethodReference>()?.let {
                    it.returnType.startsWith("Lcom/x/profile/") && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0].startsWith("Lcom/x/navigation/")
                } == true
        } == true
    },
)

@Suppress("unused")
val restoreProfileLikesTabPatch =
    patch(
        name = "NewX: Restore profile Likes tab",
        description = "Brings back the Likes tab on your own profile (New X moved it into the " +
            "History menu). Your likes stay private to you. Toggle in Piko settings " +
            "(Navigation → Profile Likes tab).",
        default = true,
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXToggle(
            id = "newx.appearance.profile_likes_tab",
            category = Categories.NAVIGATION,
            strings = settingStrings("piko_newx_profile_likes_tab_title", summary = "piko_newx_profile_likes_tab_summary"),
            order = 400,
            defaultValue = true,
        )

        execute {
            val match =
                requireExactlyOne(
                    "NewX profile tab builder",
                    ProfileTabsFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            val method = match.method
            val instructions = method.instructions.toList()

            // The profile tab list is produced by listOfNotNull(...); the register holding it is the
            // move-result immediately after that call.
            val listOfNotNullIndex =
                instructions.indexOfFirst { instruction ->
                    instruction.opcode == Opcode.INVOKE_STATIC &&
                        instruction.getReference<MethodReference>()
                            ?.let {
                                it.definingClass == "Lkotlin/collections/CollectionsKt;" &&
                                    it.name == "listOfNotNull"
                            } == true
                }.takeIf { it >= 0 }
                    ?: throw PatchException("NewX profile tabs: listOfNotNull not found")

            val listResult = instructions[listOfNotNullIndex + 1]
            if (listResult.opcode != Opcode.MOVE_RESULT_OBJECT) {
                throw PatchException("NewX profile tabs: tab-list register not found")
            }
            val listRegister = (listResult as OneRegisterInstruction).registerA

            // The viewed profile's id is the 2nd argument of the ProfileTab constructions. The
            // ProfileTab holder, tab-type enum and id-type classes are all obfuscated and renamed by
            // R8 every app version, so the constructor is matched by shape instead of by name:
            // a com.x.profile.* <init> taking (tabTypeEnum, com.x.models.* id, List, int). The 2nd
            // register (registerE) holds the profile id.
            val userIdRegister =
                instructions.firstNotNullOfOrNull { instruction ->
                    (instruction as? Instruction35c)?.takeIf {
                        instruction.getReference<MethodReference>()?.let { ref ->
                            ref.name == "<init>" &&
                                ref.definingClass.startsWith("Lcom/x/profile/") &&
                                ref.parameterTypes.size == 4 &&
                                ref.parameterTypes[0].startsWith("Lcom/x/profile/") &&
                                ref.parameterTypes[1].startsWith("Lcom/x/models/") &&
                                ref.parameterTypes[2] == "Ljava/util/List;" &&
                                ref.parameterTypes[3] == "I"
                        } == true
                    }?.registerE
                } ?: throw PatchException("NewX profile tabs: profile id register not found")

            if (listRegister > 15 || userIdRegister > 15) {
                throw PatchException("NewX profile tabs: registers out of range for injection")
            }

            method.addInstructions(
                listOfNotNullIndex + 2,
                """
                    invoke-static {v$listRegister, v$userIdRegister}, $EXTENSION_DESCRIPTOR->appendIfEnabled(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;
                    move-result-object v$listRegister
                """,
            )
        }
    }
