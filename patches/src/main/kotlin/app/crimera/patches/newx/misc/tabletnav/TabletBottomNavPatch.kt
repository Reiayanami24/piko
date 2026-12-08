/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.tabletnav

import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.returnEarly

/**
 * On tablets / wide screens New X uses a "large screen" layout: the primary navigation becomes a
 * vertical side rail (and side columns appear) instead of the phone bottom navigation bar.
 *
 * Whether the large-screen layout is used comes from `com.x.compose.core.e1`, X's central
 * "is large screen" helper. It derives a boolean from the window width size class, e.g.:
 *
 *     e1.b(Composer): windowSizeClass.widthDp >= 480 -> true   // large screen
 *
 * and exposes it through the boolean accessors `b`, `d`, `f` (all `(Composer)Z`). Every adaptive
 * layout decision, including the nav rail vs bottom bar gate in the landing layout, reads one of
 * these. Forcing them all to return false makes X treat the window as a phone, so the bottom
 * navigation bar is used on tablets, the way old X did.
 */
private object IsLargeScreenFingerprint : Fingerprint(
    definingClass = "Lcom/x/compose/core/e1;",
    returnType = "Z",
    parameters = listOf("Landroidx/compose/runtime/Composer;"),
)

@Suppress("unused")
val tabletBottomNavPatch =
    patch(
        name = "NewX: Force bottom navigation bar on tablets",
        description = "Uses the phone layout (bottom navigation bar) on tablets instead of the " +
            "large-screen side navigation, the way old X did. Forces X's \"is large screen\" " +
            "checks to report a compact (phone) window.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val matches = IsLargeScreenFingerprint.matchAllOrNull().orEmpty()
            if (matches.isEmpty()) {
                throw PatchException("NewX \"is large screen\" accessors not found (com.x.compose.core.e1)")
            }
            matches.forEach { it.method.returnEarly(false) }
        }
    }
