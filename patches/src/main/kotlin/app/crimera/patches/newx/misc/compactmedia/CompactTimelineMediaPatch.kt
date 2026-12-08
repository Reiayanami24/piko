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
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val EXTENSION_DESCRIPTOR = "Lapp/morphe/extension/newx/misc/CompactMedia;"

private const val ASPECT_SOURCE_CLASS = "Lcom/x/models/media/b;"
private const val ASPECT_SOURCE_NAME = "a"

/**
 * Caps how tall New X renders timeline media (images, GIFs, videos).
 *
 * New X's feed redesign lets timeline media show uncropped up to a 3:4 portrait ratio (an aspect
 * ratio, width / height, of 0.75), so tall media dominates the feed, the profile grid and search.
 * The media's display aspect ratio comes from `com.x.models.media.b.a()F` (width / height), which is
 * read by every post-rendering composable in `com.x.urt.items.post.*`:
 * - `...post.media.c0.a` builds the image layout bounds (search / explore).
 * - `...post.n1.b` builds the media container (home / profile, including inline video).
 * - `...post.x6.invoke` sizes post media.
 *
 * Every `b.a()` read in that package is routed through {@code CompactMedia.clamp(F)F}, which raises
 * the ratio to the minimum chosen in Piko settings (Appearance → Compact timeline media) so portrait
 * media is shorter. Inline quote tweets / DMs go through `com.x.ui.common.media.o1.k`, whose final
 * aspect-ratio float is clamped too. "Off" returns the value unchanged (stock behaviour); landscape
 * media is never affected, and the clamp is scoped to post rendering so it never touches the camera,
 * composer previews or the full-screen viewer.
 */
private object TimelinePostMediaAspectFingerprint : Fingerprint(
    definingClass = "Lcom/x/urt/items/post/",
    filters = listOf(
        methodCall(definingClass = ASPECT_SOURCE_CLASS, name = ASPECT_SOURCE_NAME),
    ),
)

private object InlineMediaAspectResolverFingerprint : Fingerprint(
    returnType = "Lkotlin/Pair;",
    filters = listOf(
        methodCall(definingClass = ASPECT_SOURCE_CLASS, name = ASPECT_SOURCE_NAME),
        methodCall(definingClass = "Lkotlin/ranges/RangesKt;", name = "coerceIn"),
        methodCall(definingClass = "Ljava/lang/Float;", name = "valueOf"),
    ),
)

@Suppress("unused")
val compactTimelineMediaPatch =
    patch(
        name = "NewX: Compact timeline media",
        description = "Caps how tall images, GIFs and videos are rendered in the timeline, profile " +
            "and search so tall media does not dominate the feed, like old X. Pick the cap in Piko " +
            "settings (Appearance → Compact timeline media).",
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
            clampTimelinePostMediaAspect()
            clampInlineMediaAspect()
        }
    }

/**
 * Timeline post path: clamp every media aspect-ratio read (`com.x.models.media.b.a()`) in the
 * post-rendering composables, right where each is produced, before it is used to lay out the media.
 */
private fun clampTimelinePostMediaAspect() {
    val matches =
        TimelinePostMediaAspectFingerprint.matchAllOrNull().orEmpty()
    if (matches.isEmpty()) {
        throw PatchException("NewX timeline post media aspect readers not found")
    }

    matches.forEach { match ->
        val method = match.method
        val instructions = method.instructions.toList()

        // Indices of every `b.a()` invoke in this method.
        val aspectCallIndices =
            instructions.indices.filter { index ->
                val instruction = instructions[index]
                instruction.getReference<MethodReference>()
                    ?.let {
                        it.definingClass == ASPECT_SOURCE_CLASS &&
                            it.name == ASPECT_SOURCE_NAME &&
                            it.returnType == "F" &&
                            it.parameterTypes.isEmpty()
                    } == true
            }

        // Insert in reverse so earlier indices stay valid as instructions are added.
        aspectCallIndices.reversed().forEach { callIndex ->
            val moveResult = instructions.getOrNull(callIndex + 1)
            if (moveResult?.opcode != Opcode.MOVE_RESULT) {
                throw PatchException(
                    "NewX timeline media: move-result not found after b.a() in " +
                        "${method.name} at $callIndex",
                )
            }
            val register = (moveResult as OneRegisterInstruction).registerA
            if (register > 15) {
                throw PatchException(
                    "NewX timeline media: aspect register v$register out of range in ${method.name}",
                )
            }
            method.addInstructions(
                callIndex + 2,
                """
                    invoke-static {v$register}, $EXTENSION_DESCRIPTOR->clamp(F)F
                    move-result v$register
                """,
            )
        }
    }
}

/**
 * Inline path: clamp the final aspect-ratio float the resolver boxes into its `Pair`, which all of
 * its branches converge on just before the `Pair` is built.
 */
private fun clampInlineMediaAspect() {
    val match =
        requireExactlyOne(
            "NewX inline media aspect-ratio resolver",
            InlineMediaAspectResolverFingerprint.matchAllOrNull().orEmpty(),
        ) { "${it.classDef.type}->${it.method.name}" }

    val method = match.method
    val instructions = method.instructions.toList()

    val pairInitIndex =
        instructions.indexOfFirst { instruction ->
            instruction.opcode == Opcode.NEW_INSTANCE &&
                instruction.getReference<TypeReference>()?.type == "Lkotlin/Pair;"
        }.takeIf { it >= 0 }
            ?: throw PatchException("NewX inline media resolver: Pair construction not found")

    val valueOfIndex =
        (pairInitIndex - 1 downTo 0).firstOrNull { index ->
            val instruction = instructions[index]
            instruction.opcode == Opcode.INVOKE_STATIC &&
                instruction.getReference<MethodReference>()
                    ?.let { it.definingClass == "Ljava/lang/Float;" && it.name == "valueOf" } == true
        } ?: throw PatchException("NewX inline media resolver: final Float.valueOf not found")

    val ratioRegister = (instructions[valueOfIndex] as Instruction35c).registerC

    method.addInstructions(
        valueOfIndex,
        """
            invoke-static {v$ratioRegister}, $EXTENSION_DESCRIPTOR->clamp(F)F
            move-result v$ratioRegister
        """,
    )
}
