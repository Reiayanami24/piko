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
import app.morphe.patcher.string
import app.morphe.patcher.util.returnEarly

/**
 * On tablets / wide screens New X shows a persistent side navigation (the "large screen" layout:
 * `com.x.main.largescreen` with its side column), instead of the phone bottom navigation bar.
 *
 * That layout is gated by X's own feature switch `android_large_screens_sidebars_enabled`, read in
 * `com.x.featureswitches.DefaultLargeScreenLayoutFeatures` via
 * `FeatureSwitchesRepository.peekBoolean(...)`. The value flows through two boolean accessors
 * (`peekLiveValue()` and `isSidebarsEnabled()`), both of which carry the flag name as a string
 * literal. (Piko's generic feature-flag override only hooks `getBoolean`, not `peekBoolean`, so it
 * cannot turn this off — it must be forced directly.)
 *
 * Forcing those accessors to return false makes X use the phone layout with the bottom navigation
 * bar on tablets, the way old X did.
 */
private const val SIDEBARS_FLAG = "android_large_screens_sidebars_enabled"

private object LargeScreenSidebarsEnabledFingerprint : Fingerprint(
    returnType = "Z",
    filters = listOf(string(SIDEBARS_FLAG)),
)

@Suppress("unused")
val tabletBottomNavPatch =
    patch(
        name = "NewX: Force bottom navigation bar on tablets",
        description = "Uses the phone layout (bottom navigation bar) on tablets instead of the " +
            "large-screen side navigation, the way old X did. Disables X's " +
            "android_large_screens_sidebars_enabled behavior.",
        default = true,
    ) {
        unsupportedOnMount(default = false)
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        execute {
            val matches = LargeScreenSidebarsEnabledFingerprint.matchAllOrNull().orEmpty()
            if (matches.isEmpty()) {
                throw PatchException(
                    "NewX large-screen sidebars gate not found ($SIDEBARS_FLAG)",
                )
            }
            // Both the live-value accessor and the enabled accessor carry the flag string; force
            // every boolean accessor of this flag to report "disabled".
            matches.forEach { it.method.returnEarly(false) }
        }
    }
