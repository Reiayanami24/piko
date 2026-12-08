/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.compactmedia

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSingleChoice
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.choice
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val EXTENSION_DESCRIPTOR = "Lapp/morphe/extension/newx/misc/CompactMedia;"

/**
 * Caps how tall New X renders timeline media (images, GIFs, videos).
 *
 * New X's feed redesign sizes all timeline media through one resolver
 * (`com.x.ui.common.media.o1.k`, returning `Pair<Float aspectRatio, Boolean>`), which clamps the
 * display aspect ratio (width / height) to a minimum of 0.75 (3:4 portrait). That lets tall media
 * take up far more of the feed than old X did.
 *
 * Every branch of the resolver converges on a final aspect-ratio float that is boxed with
 * `Float.valueOf` immediately before the `Pair` is built. That float is routed through
 * {@code CompactMedia.clamp(F)F}, which raises it to the minimum chosen in Piko settings (Appearance
 * → Compact timeline media) so portrait media is shorter. When the setting is "off" the value is
 * returned unchanged, so the resolver behaves exactly as stock. Landscape media is never affected.
 */
private object MediaAspectRatioResolverFingerprint : Fingerprint(
    returnType = "Lkotlin/Pair;",
    filters = listOf(
        methodCall(definingClass = "Lcom/x/models/media/b;", name = "a"),
        methodCall(definingClass = "Lkotlin/ranges/RangesKt;", name = "coerceIn"),
        methodCall(definingClass = "Ljava/lang/Float;", name = "valueOf"),
    ),
)

@Suppress("unused")
val compactTimelineMediaPatch =
    patch(
        name = "NewX: Compact timeline media",
        description = "Caps how tall images, GIFs and videos are rendered in the timeline so tall " +
            "media does not dominate the feed, like old X. Pick the cap in Piko settings " +
            "(Appearance → Compact timeline media).",
        default = true,
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch)

        newXSingleChoice(
            id = "newx.appearance.compact_media",
            category = Categories.APPEARANCE,
            strings = settingStrings("piko_newx_compact_media"),
            order = 260,
            defaultValue = "1.0",
            options =
                listOf(
                    choice("off", "piko_newx_compact_media_off"),
                    choice("1.0", "piko_newx_compact_media_square"),
                    choice("1.25", "piko_newx_compact_media_5_4"),
                    choice("1.3333", "piko_newx_compact_media_4_3"),
                    choice("1.5", "piko_newx_compact_media_3_2"),
                ),
        )

        execute {
            val match =
                requireExactlyOne(
                    "NewX timeline media aspect-ratio resolver",
                    MediaAspectRatioResolverFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            val method = match.method
            val instructions = method.instructions.toList()

            // The resolver builds Pair<Float aspectRatio, Boolean>. All branches converge on a final
            // aspect-ratio float boxed by the Float.valueOf immediately preceding that Pair.
            val pairInitIndex =
                instructions.indexOfFirst { instruction ->
                    instruction.opcode == Opcode.NEW_INSTANCE &&
                        instruction.getReference<TypeReference>()?.type == "Lkotlin/Pair;"
                }.takeIf { it >= 0 }
                    ?: throw PatchException("NewX media resolver: Pair construction not found")

            val valueOfIndex =
                (pairInitIndex - 1 downTo 0).firstOrNull { index ->
                    val instruction = instructions[index]
                    instruction.opcode == Opcode.INVOKE_STATIC &&
                        instruction.getReference<MethodReference>()
                            ?.let { it.definingClass == "Ljava/lang/Float;" && it.name == "valueOf" } == true
                } ?: throw PatchException("NewX media resolver: final Float.valueOf not found")

            // Register holding the final aspect-ratio float that feeds Float.valueOf.
            val ratioRegister =
                (instructions[valueOfIndex] as Instruction35c).registerC

            method.addInstructions(
                valueOfIndex,
                """
                    invoke-static {v$ratioRegister}, $EXTENSION_DESCRIPTOR->clamp(F)F
                    move-result v$ratioRegister
                """,
            )
        }
    }
