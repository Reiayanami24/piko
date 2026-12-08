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
        if (min <= 0f || Float.isNaN(ratio)) {
            return ratio;
        }
        return ratio < min ? min : ratio;
    }

    private static float minAspectRatio() {
        String value = SettingsRegistry.getStringOrDefault(SETTING, "off");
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
