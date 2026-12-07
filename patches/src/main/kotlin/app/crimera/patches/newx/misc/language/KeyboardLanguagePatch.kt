/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.language

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import com.android.tools.smali.dexlib2.Opcode

/**
 * New X is a Jetpack Compose app. Every Compose text field, when it builds the input connection
 * for the keyboard, copies the app's current locale into `EditorInfo.hintLocales`:
 *
 *     androidx/compose/foundation/text/input/internal/<obf>;->H(Landroid/view/inputmethod/EditorInfo; ...)V
 *         iput-object vLocaleList, vEditorInfo, Landroid/view/inputmethod/EditorInfo;->hintLocales:Landroid/os/LocaleList;
 *
 * Android forwards that hint to the keyboard (Gboard etc.), which then switches its language to
 * match X's in-app language. There is exactly one such write in the whole app.
 *
 * Removing the write leaves `hintLocales` unset, so the keyboard keeps the system/last-used
 * language regardless of X's in-app language. Translation is unaffected: the UI is translated
 * from the app's resource configuration, not from this IME hint.
 */
private object ComposeImeHintLocalesFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "Landroid/view/inputmethod/EditorInfo;",
            name = "hintLocales",
        ),
    ),
)

@Suppress("unused")
val keyboardLanguagePatch =
    patch(
        name = "NewX: Keep keyboard independent of app language",
        description = "Stops the touch keyboard from switching language when you change X's in-app " +
            "language. X still translates its own screens; only the keyboard's language hint is " +
            "suppressed, so it stays on your system/last-used language.",
        default = false,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val match =
                requireExactlyOne(
                    "NewX Compose EditorInfo.hintLocales write",
                    ComposeImeHintLocalesFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            val index = match.instructionMatches.first().index
            val instruction = match.method.getInstruction(index)
            if (instruction.opcode != Opcode.IPUT_OBJECT) {
                throw PatchException(
                    "NewX hintLocales write is not iput-object: ${instruction.opcode}",
                )
            }
            // Drop the hint write; the computed LocaleList is simply discarded.
            match.method.replaceInstruction(index, "nop")
        }
    }
