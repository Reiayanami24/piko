/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.misc;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.shared.Logger;

/** Scrolls the search tab to the top when its button is pressed again. X opens the search field instead. */
public final class SearchTabScroll {
    private static final String SETTING = "newx.navigation.search_tab_scroll";

    private SearchTabScroll() {
    }

    /**
     * Injection point.
     *
     * @return Whether the press is handled. If not, X opens the search field as usual.
     */
    public static boolean scroll(Object searchTab) {
        try {
            if (!SettingsRegistry.getBooleanOrDefault(SETTING, true)) return false;
            Object page = openPage(searchTab);
            // A page that is still loading is at its top already.
            if (page != null) scrollToTop(page);
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "Cannot scroll the search tab", ex);
            return false;
        }
    }

    // Filled in during patching, as the names of X change with every version.

    private static Object openPage(Object searchTab) {
        return null;
    }

    private static void scrollToTop(Object page) {
    }
}
