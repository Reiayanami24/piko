/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.misc;

import java.util.Locale;

import app.morphe.extension.crimera.settings.SettingsRegistry;

/**
 * Runtime-selected in-app display language for New X.
 * <p>
 * The patched {@code com.x.android} locale source and the request-language header method call into
 * this class, so changing the "Display language" setting takes effect on the next app start without
 * re-patching. A blank / "system" value means no override (X follows the system language).
 */
public final class DisplayLanguage {

    private static final String SETTING = "newx.appearance.display_language";

    private DisplayLanguage() {
    }

    private static String tag() {
        String value;
        try {
            value = SettingsRegistry.getStringOrDefault(SETTING, "");
        } catch (Throwable ignored) {
            // Read can happen before the settings registry is ready this early in startup.
            return "";
        }
        if (value == null) {
            return "";
        }
        value = value.trim();
        return value.equals("system") ? "" : value;
    }

    /**
     * Injection point. The locale X applies to its own resources. This replaces X's display-locale
     * source method ({@code MainActivity.attachBaseContext} feeds the result straight into
     * {@code Configuration.setLocale(...)} / {@code createConfigurationContext(...)}), so it must
     * never return {@code null}: X 12.53's locale pipeline throws on a null locale, which crashed
     * the app on boot whenever no in-app language override was set (the default "system" value).
     * "Follow system" is therefore expressed as the current default locale, not null. Also hardened
     * so a settings-registry read that is not ready this early in startup can never crash boot.
     */
    public static Locale getLocaleOrNull() {
        try {
            String tag = tag();
            return tag.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(tag);
        } catch (Throwable ignored) {
            return Locale.getDefault();
        }
    }

    /**
     * Injection point. The language X reports to its servers (Accept-Language /
     * X-Twitter-Client-Language), so server-driven content matches the display language. Falls back
     * to the system language when no override is set.
     */
    public static String getHeaderLanguage() {
        String tag = tag();
        if (tag.isEmpty()) {
            String language = Locale.getDefault().getLanguage();
            return (language == null || language.isEmpty()) ? "en" : language;
        }
        int dash = tag.indexOf('-');
        return dash > 0 ? tag.substring(0, dash) : tag;
    }
}
