/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.tabletnav

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c

private const val WINDOW_SIZE_CLASS_DESCRIPTOR =
    "Landroidx/compose/material3/windowsizeclass/c;"

/**
 * New X (Jetpack Compose) chooses a side navigation rail instead of the bottom bar on wide
 * (tablet) windows. The choice comes from the Material3 WindowSizeClass: one factory computes a
 * width-size-class byte and a height-size-class byte from the window size and constructs the
 * WindowSizeClass:
 *
 *     ...;->d(Composer)...                       // the only caller of the ctor below
 *         invoke-direct {vThis, vWidth, vHeight}, <windowsizeclass>/c;-><init>(II)V
 *
 * Byte 0 is the smallest class (Compact = phone width). Forcing the width byte to 0 makes the
 * whole app treat the screen as a phone, so the bottom navigation bar is used on tablets, the
 * way old X did. Height is left untouched.
 */
private object WindowSizeClassFactoryFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            definingClass = WINDOW_SIZE_CLASS_DESCRIPTOR,
            name = "<init>",
            parameters = listOf("I", "I"),
            returnType = "V",
        ),
    ),
)

@Suppress("unused")
val tabletBottomNavPatch =
    patch(
        name = "NewX: Force bottom navigation bar on tablets",
        description = "Uses the phone layout (bottom navigation bar) on tablets instead of the " +
            "side navigation rail, the way old X did. Forces the Material3 window width size " +
            "class to Compact.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val match =
                requireExactlyOne(
                    "NewX WindowSizeClass factory",
                    WindowSizeClassFactoryFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            val callIndex = match.instructionMatches.first().index
            val call = match.method.getInstruction<Instruction35c>(callIndex)
            if (call.registerCount != 3) {
                throw PatchException(
                    "NewX WindowSizeClass constructor call has ${call.registerCount} registers, expected 3",
                )
            }
            // invoke-direct {this, widthByte, heightByte}; widthByte is the first argument.
            val widthRegister = call.registerD
            match.method.addInstructions(callIndex, "const/4 v$widthRegister, 0x0")
        }
    }
