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
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element

/**
 * The thin AppCompat wrapper around the framework per-app-locale setter:
 *
 *     Landroidx/appcompat/app/<obf>;->b(Ljava/lang/Object;Landroid/os/LocaleList;)V
 *         Landroid/app/LocaleManager;->setApplicationLocales(Landroid/os/LocaleList;)V
 *
 * It is the only method in the app that calls the framework setter, so it uniquely identifies
 * AppCompat's "push the chosen locale to the OS" path.
 */
private object LocaleManagerSetWrapperFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        methodCall(
            definingClass = "Landroid/app/LocaleManager;",
            name = "setApplicationLocales",
        ),
    ),
)

/**
 * AppCompat's per-app-locale sync (`AppCompatDelegate`'s API33 branch). Two sibling methods read
 * `Build.VERSION.SDK_INT`, compare it to 33, and call `LocaleList.toLanguageTags()`:
 *
 *  - one applies the locale to the OS (calls the setter wrapper above) — the keyboard driver,
 *  - one applies the locale to the app's own resources (does not) — keeps the UI translated.
 *
 * We match both, then keep only the one that invokes the setter wrapper.
 */
private object AppCompatLocaleSyncFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.SGET,
            definingClass = "Landroid/os/Build\$VERSION;",
            name = "SDK_INT",
        ),
        literal(33),
        methodCall(
            definingClass = "Landroid/os/LocaleList;",
            name = "toLanguageTags",
            returnType = "Ljava/lang/String;",
        ),
    ),
)

private fun MethodReference.descriptor(): String =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

@Suppress("unused")
val keyboardLanguagePatch =
    patch(
        name = "NewX: Keep keyboard independent of app language",
        description = "Stops the touch keyboard from switching language when you change X's in-app " +
            "language. X applies your chosen language to its own screens only, instead of registering " +
            "it with Android as a per-app language (which is what makes the keyboard follow).",
        default = false,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            // 1) Drop the per-app-language declaration so Android no longer treats X as a
            //    per-app-language app at all.
            document("AndroidManifest.xml").use { manifest ->
                val application = manifest.getElementsByTagName("application").item(0) as Element
                application.removeAttribute("android:localeConfig")
            }

            // 2) Resolve the unique AppCompat wrapper that calls the framework setter.
            val wrapper =
                requireExactlyOne(
                    "NewX LocaleManager.setApplicationLocales wrapper",
                    LocaleManagerSetWrapperFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }
            val wrapperDescriptor =
                "${wrapper.classDef.type}->${wrapper.method.name}" +
                    "(${wrapper.method.parameterTypes.joinToString("")})${wrapper.method.returnType}"

            // 3) Of the SDK_INT/33/toLanguageTags methods, keep only the one that pushes to the OS.
            val gateCandidates =
                AppCompatLocaleSyncFingerprint.matchAllOrNull().orEmpty().filter { candidate ->
                    candidate.method.instructions.any { instruction ->
                        instruction.getReference<MethodReference>()?.descriptor() == wrapperDescriptor
                    }
                }
            val gate =
                requireExactlyOne(
                    "NewX AppCompat per-app locale OS-sync gate",
                    gateCandidates,
                ) { "${it.classDef.type}->${it.method.name}" }

            // 4) Force the `SDK_INT < 33` guard to always take the in-app (compat) branch by
            //    replacing the compared constant (33) with a value no SDK level reaches, so the
            //    framework setter is never called. The UI still translates via the sibling method.
            val constIndex = gate.instructionMatches[1].index
            val constInstruction = gate.method.getInstruction(constIndex)
            if (constInstruction.opcode != Opcode.CONST_16) {
                throw PatchException(
                    "NewX per-app locale gate constant is not const/16: ${constInstruction.opcode}",
                )
            }
            val register = (constInstruction as OneRegisterInstruction).registerA
            gate.method.replaceInstruction(constIndex, "const/16 v$register, 0x7fff")
        }
    }
