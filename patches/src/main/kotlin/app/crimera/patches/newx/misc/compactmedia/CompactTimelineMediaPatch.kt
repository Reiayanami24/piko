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
private const val MEDIA_MODELS = "Lcom/x/models/media/"
private const val MODIFIER = "Landroidx/compose/ui/Modifier;"

/**
 * Caps how tall New X renders timeline media (images, GIFs, videos).
 *
 * New X's feed redesign lets timeline media show uncropped up to a 3:4 portrait ratio (an aspect
 * ratio, width / height, of 0.75), so tall media dominates the feed, the profile and search. The
 * media's display aspect ratio comes from `com.x.models.media.b.a()F` (width / height).
 *
 * A feed post can be rendered by several different composables depending on its content — a plain
 * image, a card, a quote tweet, or a video each use a different renderer — so clamping only the main
 * `com.x.urt.items.post.*` image path left other kinds of media uncapped ("some are fine, others are
 * too big"). This clamps every `b.a()` read across all of the inline-media rendering packages
 * (see {@link #INLINE_MEDIA_PACKAGES}), routing each through {@code CompactMedia.clamp(F)F} which
 * raises the ratio to the minimum chosen in Piko settings (Appearance → Compact timeline media).
 * Inline quote tweets go through `com.x.ui.common.media.o1.k`, whose final aspect-ratio float is
 * clamped at the `Pair` instead (so its internal crop logic is untouched). "Off" returns the value
 * unchanged; landscape media is never affected; the camera, composer and full-screen viewer are
 * excluded, so only inline timeline/feed media is capped.
 */
private object MediaAspectReaderFingerprint : Fingerprint(
    filters = listOf(
        methodCall(definingClass = ASPECT_SOURCE_CLASS, name = ASPECT_SOURCE_NAME),
    ),
)

/**
 * Rendering packages whose inline media should be capped (feed/profile/search posts, inline media,
 * quote tweets, cards). The video player (`media/playback/ui`) and the full-screen video tab
 * (`video/tab`) are deliberately excluded so full-screen video keeps its real aspect ratio; inline
 * video container sizing is already covered via `urt/items/post/n1.b`.
 */
private val INLINE_MEDIA_PACKAGES =
    listOf(
        "Lcom/x/urt/items/",
        "Lcom/x/ui/common/media/",
        "Lcom/x/ui/common/post/",
        "Lcom/x/cards/impl/",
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
        dependsOn(newXExtensionPatch)

        newXSingleChoice(
            id = "newx.appearance.compact_media",
            category = Categories.APPEARANCE,
            strings = settingStrings("piko_newx_compact_media_title", summary = "piko_newx_compact_media_summary"),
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
            clampInlineMediaAspectReads()
            clampInlineMediaAspect()
        }
    }

/**
 * Clamp every media aspect-ratio read (`com.x.models.media.b.a()`) in the inline-media rendering
 * packages, right where each value is produced, before it is used to lay out the media. This covers
 * the different renderers a feed post can use (image, card, quote, video). `o1.k` is skipped here
 * because its final value is clamped at its `Pair` instead; the camera, composer and full-screen
 * viewer are never in the package list, so they are untouched.
 */
private fun clampInlineMediaAspectReads() {
    val matches = MediaAspectReaderFingerprint.matchAllOrNull().orEmpty()
    if (matches.isEmpty()) {
        throw PatchException("NewX media aspect readers not found")
    }

    // The inline resolver (o1.k in 12.48.x, q1.k in 12.50.x) is clamped at its Pair instead, so its
    // internal reads must not also be clamped here. Resolve it by structure rather than by its
    // obfuscated class name, which R8 reshuffles between app versions.
    val resolver = InlineMediaAspectResolverFingerprint.matchAllOrNull().orEmpty().singleOrNull()
    val resolverType = resolver?.classDef?.type
    val resolverName = resolver?.method?.name

    var clamped = 0
    matches.forEach { match ->
        val type = match.classDef.type
        if (INLINE_MEDIA_PACKAGES.none { type.startsWith(it) }) return@forEach
        // Don't double-clamp the inline resolver's reads (handled at its Pair).
        if (type == resolverType && match.method.name == resolverName) return@forEach

        // The picture shown until a video plays. The full-screen player uses it too, where it must keep
        // the real shape of the video. R8 moves it in and out of the packages above.
        val parameters = match.method.parameterTypes.map(CharSequence::toString)
        if (parameters.take(2).let { it.size == 2 && it[0].startsWith(MEDIA_MODELS) && it[1] == MODIFIER }) return@forEach

        val method = match.method
        val instructions = method.instructions.toList()

        val aspectCallIndices =
            instructions.indices.filter { index ->
                instructions[index].getReference<MethodReference>()
                    ?.let {
                        it.definingClass == ASPECT_SOURCE_CLASS &&
                            it.name == ASPECT_SOURCE_NAME &&
                            it.returnType == "F" &&
                            it.parameterTypes.isEmpty()
                    } == true
            }

        // Insert in reverse so earlier indices stay valid as instructions are added.
        aspectCallIndices.reversed().forEach skip@{ callIndex ->
            val moveResult = instructions.getOrNull(callIndex + 1)
            if (moveResult?.opcode != Opcode.MOVE_RESULT) return@skip
            val register = (moveResult as OneRegisterInstruction).registerA
            // invoke-static can only address v0..v15; skip reads whose register is higher rather
            // than failing the whole patch.
            if (register > 15) return@skip
            method.addInstructions(
                callIndex + 2,
                """
                    invoke-static {v$register}, $EXTENSION_DESCRIPTOR->clamp(F)F
                    move-result v$register
                """,
            )
            clamped++
        }
    }

    if (clamped == 0) {
        throw PatchException("NewX media: no aspect reads were clamped")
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
