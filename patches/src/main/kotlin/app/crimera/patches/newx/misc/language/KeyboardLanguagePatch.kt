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
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import com.android.tools.smali.dexlib2.Opcode

/**
 * New X follows the in-app language with the touch keyboard through two channels, both removed here:
 *
 * 1) Android system per-app language. When X's App-language picker applies a locale, AppCompat
 *    registers it with the OS via `LocaleManager.setApplicationLocales(...)`. Gboard reads that
 *    per-app locale and switches. There is exactly one call to the framework setter in the app
 *    (AppCompat's API33 wrapper). X still translates its own UI without it, because X applies the
 *    locale to its own resources via `createConfigurationContext` in `attachBaseContext` (both
 *    `MainActivity` and AppCompat do this), driven by X's own ApplicationLocalesStore — not by the
 *    OS locale. So dropping the OS registration frees the keyboard while the UI still translates.
 *
 * 2) Compose text fields copy the app locale into `EditorInfo.hintLocales` when building the input
 *    connection (one write in Compose's text-input internals). That is also dropped so Compose
 *    fields do not hint the keyboard either.
 *
 * `android:localeConfig` and the language picker are left untouched, so you can still change the
 * app language normally.
 */
private object LocaleManagerSetFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        methodCall(
            definingClass = "Landroid/app/LocaleManager;",
            name = "setApplicationLocales",
        ),
    ),
)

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
            "language. X still translates its own screens; the app just no longer tells Android or " +
            "the keyboard which language to use, so the keyboard stays on your system/last-used one.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            // 1) Do not register the chosen locale with the OS (keyboard follows via this).
            val localeManagerCall =
                requireExactlyOne(
                    "NewX LocaleManager.setApplicationLocales call",
                    LocaleManagerSetFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }
            val setterIndex = localeManagerCall.instructionMatches.first().index
            localeManagerCall.method.replaceInstruction(setterIndex, "nop")

            // 2) Do not hint Compose text fields' input connections with the app locale.
            val hintWrite =
                requireExactlyOne(
                    "NewX Compose EditorInfo.hintLocales write",
                    ComposeImeHintLocalesFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }
            val hintIndex = hintWrite.instructionMatches.first().index
            if (hintWrite.method.getInstruction(hintIndex).opcode != Opcode.IPUT_OBJECT) {
                throw PatchException("NewX hintLocales write is not iput-object")
            }
            hintWrite.method.replaceInstruction(hintIndex, "nop")
        }
    }
