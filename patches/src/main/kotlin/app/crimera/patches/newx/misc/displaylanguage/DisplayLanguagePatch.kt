/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.displaylanguage

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

/**
 * Gives New X its own in-app display language, independent of Android's per-app language.
 *
 * `MainActivity.attachBaseContext` reads the display locale from an obfuscated locale source
 * (`com.x.android.z0.b()Ljava/util/Locale;`); if it is non-null, X applies it to its own resources
 * via `createConfigurationContext` (so the UI is translated) — without using Android's per-app
 * language. The touch keyboard follows Android's per-app language, not this, so forcing this source
 * to return a chosen locale translates X while leaving the keyboard on the system language.
 *
 * Usage: set the "Display language" option to a BCP-47 tag (e.g. `ja`), and leave Android's
 * per-app "App language" for X on *System default*.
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

/**
 * Compose copies the app locale into `EditorInfo.hintLocales` when building a text field's input
 * connection (exactly one such write in the app). That hint is what makes the keyboard follow the
 * app language, so it is dropped: the keyboard then keeps the system/last-used language.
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

/**
 * On startup X syncs its display language to Android's per-app language via AppCompat's wrapper
 * around `LocaleManager.setApplicationLocales(...)`. That OS registration is what makes the keyboard
 * follow again after a restart (even with the Android App-language set to System default). There is
 * exactly one call to the framework setter in the app; nop it so X never registers an OS per-app
 * locale. X's own UI still translates via createConfigurationContext, independent of this.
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

/**
 * The language X tells its servers (the `Accept-Language` and `X-Twitter-Client-Language` headers,
 * which the server uses to localize server-driven content such as the Explore tabs and trend
 * category labels) is built in `com.x.xinfra.headers.e.c()` from the *application* context's locale
 * — which stays the system language even when the UI is overridden per-activity. Overriding it to
 * the chosen tag makes the server send content in that language, without touching the OS locale.
 */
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
        description = "Sets X's display language on its own, so the touch keyboard does not follow " +
            "it. Enter a BCP-47 language tag (e.g. \"ja\", \"en\", \"es\"); leave blank to disable. " +
            "Keep Android's per-app \"App language\" for X on System default.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val displayLanguage by stringOption(
            key = "displayLanguage",
            default = "",
            title = "Display language (BCP-47 tag)",
            description = "e.g. ja, en, es. Leave blank to not override X's display language.",
            required = false,
        )

        execute {
            // Always stop Compose text fields from hinting the keyboard with the app locale.
            // The fingerprint anchors on the single iput-object to EditorInfo.hintLocales.
            ComposeImeHintLocalesFingerprint.matchAllOrNull().orEmpty().forEach { match ->
                match.method.replaceInstruction(match.instructionMatches.first().index, "nop")
            }

            // Always stop X from registering its language with Android's per-app language on startup,
            // which is what makes the keyboard follow again after a restart.
            LocaleManagerSetFingerprint.matchAllOrNull().orEmpty().forEach { match ->
                match.method.replaceInstruction(match.instructionMatches.first().index, "nop")
            }

            val tag = displayLanguage?.trim().orEmpty()
            if (tag.isEmpty()) return@execute

            val attachBaseContext =
                requireExactlyOne(
                    "NewX attachBaseContext locale applier",
                    AttachBaseContextLocaleFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            // The no-argument Locale-returning call whose result is applied to the configuration.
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

            // Return the chosen locale unconditionally; X applies it through its own code path.
            localeMethod.addInstructions(
                0,
                """
                    const-string v0, "$tag"
                    invoke-static {v0}, Ljava/util/Locale;->forLanguageTag(Ljava/lang/String;)Ljava/util/Locale;
                    move-result-object v0
                    return-object v0
                """,
            )

            // Also tell X's servers this language, so server-driven content (Explore tabs, trend
            // category labels, etc.) is localized to match. The header value is the language subtag.
            val headerLanguage = tag.substringBefore('-').substringBefore('_')
            requireExactlyOne(
                "NewX server language header method",
                HeaderLanguageFingerprint.matchAllOrNull().orEmpty(),
            ) { "${it.classDef.type}->${it.method.name}" }.method.addInstructions(
                0,
                """
                    const-string v0, "$headerLanguage"
                    return-object v0
                """,
            )
        }
    }
