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
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.patch

/**
 * On tablets / wide screens New X uses a "large screen" layout: the primary navigation becomes a
 * vertical side rail instead of the phone bottom navigation bar.
 *
 * Whether that layout is used is decided from the window's size class. New X computes the window
 * size class in exactly one place — `com.x.compose.core.m.O(Context)` — from the real window
 * metrics (`androidx.window.layout` bounds → width/height dp → a breakpoint class). This single
 * method feeds both the Compose layer (`e1`) *and* the component/state layer
 * (`com.x.android.main.o` and the orientation listener) that actually drives the navigation layout,
 * which is why patching the Compose-only accessors did nothing.
 *
 * Forcing it to return the smallest class (`WindowSizeClass(0, 0)`, the same compact value the
 * method itself uses as its fallback) makes X treat the window as a phone everywhere, so the bottom
 * navigation bar is used on tablets, the way old X did.
 */
private object WindowSizeClassComputeFingerprint : Fingerprint(
    returnType = "Landroidx/window/core/layout/a;",
    parameters = listOf("Landroid/content/Context;"),
    filters = listOf(
        methodCall(
            definingClass = "Landroidx/window/layout/m;",
            name = "a",
            parameters = listOf("Landroid/content/Context;"),
        ),
        methodCall(definingClass = "Landroid/graphics/Rect;", name = "width"),
    ),
)

@Suppress("unused")
val tabletBottomNavPatch =
    patch(
        name = "NewX: Force bottom navigation bar on tablets",
        description = "Uses the phone layout (bottom navigation bar) on tablets instead of the " +
            "large-screen side navigation, the way old X did. Forces X's window size class to " +
            "compact so the whole app lays out as a phone.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val compute =
                requireExactlyOne(
                    "NewX window size class computation",
                    WindowSizeClassComputeFingerprint.matchAllOrNull().orEmpty(),
                ) { "${it.classDef.type}->${it.method.name}" }

            // Return WindowSizeClass(0, 0) (the compact fallback) unconditionally.
            compute.method.addInstructions(
                0,
                """
                    new-instance v0, Landroidx/window/core/layout/a;
                    const/4 v1, 0x0
                    invoke-direct {v0, v1, v1}, Landroidx/window/core/layout/a;-><init>(II)V
                    return-object v0
                """,
            )
        }
    }
