/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.displaylanguage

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
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_DESCRIPTOR = "Lapp/morphe/extension/newx/misc/DisplayLanguage;"

/**
 * Gives New X its own in-app display language, chosen at runtime from the Piko settings and applied
 * independently of Android's per-app language — so the touch keyboard does not follow it.
 *
 * - `MainActivity.attachBaseContext` reads the display locale from an obfuscated source
 *   (`com.x.android.z0.b()Ljava/util/Locale;`) and, if non-null, applies it via
 *   `createConfigurationContext` (translating the UI) without using Android's per-app language.
 *   That source is redirected to {@code DisplayLanguage.getLocaleOrNull()}.
 * - The request-language headers (`Accept-Language` / `X-Twitter-Client-Language`, built in
 *   `com.x.xinfra.headers.e.c()`) are redirected to {@code DisplayLanguage.getHeaderLanguage()} so
 *   server-driven content (Explore tabs, trend labels) matches.
 * - Compose's `EditorInfo.hintLocales` write and X's `LocaleManager.setApplicationLocales` startup
 *   sync are removed so the keyboard never follows the app language.
 *
 * Keep Android's per-app "App language" for X on System default; pick the language in Piko settings
 * (Appearance → Display language). Changes apply after restarting X.
 */
private object AttachBaseContextLocaleFingerprint : Fingerprint(
    name = "attachBaseContext",
    parameters = listOf("Landroid/content/Context;"),
    returnType = "V",
    filters = listOf(
        methodCall(definingClass = "Landroid/content/res/Configuration;", name = "setLocale"),
        methodCall(name = "createConfigurationContext"),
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

private object LocaleManagerSetFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        methodCall(
            definingClass = "Landroid/app/LocaleManager;",
            name = "setApplicationLocales",
        ),
    ),
)

private object HeaderLanguageFingerprint : Fingerprint(
    definingClass = "Lcom/x/xinfra/headers/",
    returnType = "Ljava/lang/String;",
    parameters = emptyList(),
    filters = listOf(
        methodCall(definingClass = "Ljava/util/Locale;", name = "getLanguage"),
        methodCall(definingClass = "Ljava/util/Locale;", name = "getCountry"),
    ),
)

@Suppress("unused")
val displayLanguagePatch =
    patch(
        name = "NewX: In-app display language",
        description = "Sets X's display language from a Piko setting (Appearance → Display " +
            "language), independently of Android, so the touch keyboard does not follow it. Keep " +
            "Android's per-app \"App language\" for X on System default. Changes apply after " +
            "restarting X.",
        default = true,
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        dependsOn(newXExtensionPatch)

        newXSingleChoice(
            id = "newx.appearance.display_language",
            category = Categories.APPEARANCE,
            strings = settingStrings("piko_newx_display_language_title", summary = "piko_newx_display_language_summary"),
            order = 250,
            defaultValue = "system",
            options =
                listOf(
                    choice("system", "piko_newx_display_language_system"),
                    choice("en", "piko_newx_display_language_en"),
                    choice("ja", "piko_newx_display_language_ja"),
                    choice("ko", "piko_newx_display_language_ko"),
                    choice("zh", "piko_newx_display_language_zh"),
                    choice("es", "piko_newx_display_language_es"),
                    choice("fr", "piko_newx_display_language_fr"),
                    choice("de", "piko_newx_display_language_de"),
                    choice("pt", "piko_newx_display_language_pt"),
                    choice("ru", "piko_newx_display_language_ru"),
                ),
        )

        execute {
            // Stop Compose text fields from hinting the keyboard with the app locale.
            // The same method clears the hint first and sets the real one later, so every write is removed.
            val hints = ComposeImeHintLocalesFingerprint.matchAllOrNull().orEmpty()
            if (hints.isEmpty()) throw PatchException("NewX keyboard language hint not found")
            hints.forEach { match ->
                val writes =
                    match.method.instructions.toList().withIndex().filter { (_, instruction) ->
                        instruction.opcode == Opcode.IPUT_OBJECT &&
                            instruction.getReference<FieldReference>()?.let {
                                it.definingClass == "Landroid/view/inputmethod/EditorInfo;" && it.name == "hintLocales"
                            } == true
                    }
                // An instruction of the same length, so nothing else moves.
                writes.forEach { (index, _) -> match.method.replaceInstruction(index, "nop") }
            }

            // Stop X from registering its language with Android's per-app language on startup.
            LocaleManagerSetFingerprint.matchAllOrNull().orEmpty().forEach { match ->
                match.method.replaceInstruction(match.instructionMatches.first().index, "nop")
            }

            // Redirect the UI locale source to the chosen in-app language (null -> system).
            val attachBaseContext =
                requireExactlyOne(
                    "NewX attachBaseContext locale applier",
                    AttachBaseContextLocaleFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }
            val localeSource =
                attachBaseContext.method.instructions.firstNotNullOfOrNull { instruction ->
                    instruction.getReference<MethodReference>()?.takeIf { reference ->
                        reference.returnType == "Ljava/util/Locale;" && reference.parameterTypes.isEmpty()
                    }
                } ?: throw PatchException("NewX display-locale source call not found in attachBaseContext")
            val localeMethod =
                mutableClassDefBy(localeSource.definingClass).methods.firstOrNull { method ->
                    method.name == localeSource.name &&
                        method.parameterTypes.isEmpty() &&
                        method.returnType == "Ljava/util/Locale;"
                } ?: throw PatchException("NewX display-locale source method not resolvable: $localeSource")
            localeMethod.addInstructions(
                0,
                """
                    invoke-static {}, $EXTENSION_DESCRIPTOR->getLocaleOrNull()Ljava/util/Locale;
                    move-result-object v0
                    return-object v0
                """,
            )

            // Redirect the server request-language header to the chosen language.
            requireExactlyOne(
                "NewX server language header method",
                HeaderLanguageFingerprint.matchAllOrNull().orEmpty(),
            ) { "${it.classDef.type}->${it.method.name}" }.method.addInstructions(
                0,
                """
                    invoke-static {}, $EXTENSION_DESCRIPTOR->getHeaderLanguage()Ljava/lang/String;
                    move-result-object v0
                    return-object v0
                """,
            )
        }
    }
