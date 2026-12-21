/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.misc;

import app.morphe.extension.crimera.settings.SettingsRegistry;

/**
 * Runtime cap on how tall timeline media (images, GIFs, videos) may be rendered in New X.
 * <p>
 * New X's feed redesign sizes every piece of timeline media through a single resolver that clamps
 * the display aspect ratio (width / height) to a minimum of 0.75 (3:4 portrait), letting tall media
 * dominate the feed. The patched resolver routes its final aspect ratio through {@link #clamp(float)};
 * raising the minimum makes tall media shorter (more compact), while landscape media is untouched.
 * <p>
 * The setting stores the minimum aspect ratio as a string (e.g. {@code "1.0"} = square). A blank or
 * {@code "off"} value means no cap, so the resolver behaves exactly as stock.
 */
public final class CompactMedia {

    private static final String SETTING = "newx.appearance.compact_media";

    private CompactMedia() {
    }

    /**
     * Injection point. Given the aspect ratio (width / height) New X computed for a piece of timeline
     * media, returns the ratio raised to the configured minimum so portrait media is not taller than
     * the chosen cap. Returns the ratio unchanged when the feature is off.
     */
    public static float clamp(float ratio) {
        float min = minAspectRatio();
        if (min <= 0f) {
            return ratio;
        }
        // Only ever touch a real, finite, positive aspect ratio. If a given renderer's read is not
        // actually a width/height ratio (R8 can route an unexpected value here on a new X build),
        // leaving it untouched avoids feeding a degenerate size into the native media/skia layer,
        // which fails with no catchable Java exception. Also ignore absurd ratios defensively.
        if (Float.isNaN(ratio) || Float.isInfinite(ratio) || ratio <= 0f || ratio > 100f) {
            return ratio;
        }
        return ratio < min ? min : ratio;
    }

    private static float minAspectRatio() {
        // Default matches the patch's UI default (Square 1:1) so the cap is active out of the box,
        // even before the user opens the setting. "off" disables it.
        String value = SettingsRegistry.getStringOrDefault(SETTING, "1.0");
        if (value == null) {
            return 0f;
        }
        value = value.trim();
        if (value.isEmpty() || value.equals("off")) {
            return 0f;
        }
        try {
            return Float.parseFloat(value);
        } catch (NumberFormatException e) {
            return 0f;
        }
    }
}
