/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profile;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.morphe.extension.crimera.settings.SettingsRegistry;

/**
 * Restores the Likes tab on the New X profile.
 * <p>
 * New X stopped emitting the Favorites (Likes) tab from the profile tab builder
 * ({@code com.x.profile.o.emit}); the tab type ({@code com.x.profile.d1.Favorites}), its navigation
 * route and its timeline loader all still exist. The patched builder calls {@link #appendIfEnabled}
 * with the finished tab list and the profile's user id, and this adds a Favorites tab so the user's
 * own likes appear on their profile again (other users' likes stay private / empty server-side).
 * <p>
 * All reflection is wrapped so that any mismatch simply returns the list unchanged — the tab bar is
 * never broken by this. The obfuscated class / enum names are specific to the targeted X build.
 */
public final class ProfileLikesTab {

    private static final String SETTING = "newx.appearance.profile_likes_tab";
    private static final String TAB_CLASS = "com.x.profile.z0";
    private static final String TAB_TYPE_CLASS = "com.x.profile.d1";
    private static final String FAVORITES = "Favorites";
    /** Kotlin synthetic default-argument mask used by the existing tab constructions. */
    private static final int DEFAULT_ARG_MASK = 12;

    private ProfileLikesTab() {
    }

    /**
     * Injection point. Returns a tab list that includes a Favorites (Likes) tab. {@code tabs} is the
     * list the profile builder produced; {@code userId} is the viewed profile's id object.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static List appendIfEnabled(List tabs, Object userId) {
        try {
            if (tabs == null || userId == null) {
                return tabs;
            }
            if (!SettingsRegistry.getBooleanOrDefault(SETTING, true)) {
                return tabs;
            }

            Class<?> tabTypeClass = Class.forName(TAB_TYPE_CLASS);
            Object favorites = Enum.valueOf((Class) tabTypeClass, FAVORITES);

            // Don't add a second Likes tab if this account already shows one.
            if (containsType(tabs, favorites)) {
                return tabs;
            }

            Class<?> tabClass = Class.forName(TAB_CLASS);
            Constructor<?> ctor = findConstructor(tabClass, tabTypeClass);
            if (ctor == null) {
                return tabs;
            }
            ctor.setAccessible(true);
            Object tab = ctor.newInstance(favorites, userId, Collections.emptyList(), DEFAULT_ARG_MASK);

            List result = new ArrayList(tabs);
            result.add(tab);
            return result;
        } catch (Throwable t) {
            // Any failure (renamed class, changed constructor, etc.) leaves the tabs untouched.
            return tabs;
        }
    }

    private static boolean containsType(List tabs, Object favorites) {
        try {
            Field typeField = null;
            for (Object tab : tabs) {
                if (tab == null) {
                    continue;
                }
                if (typeField == null) {
                    typeField = tab.getClass().getDeclaredField("a");
                    typeField.setAccessible(true);
                }
                if (favorites.equals(typeField.get(tab))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // If we can't tell, fall through and allow the add.
        }
        return false;
    }

    private static Constructor<?> findConstructor(Class<?> tabClass, Class<?> tabTypeClass) {
        for (Constructor<?> c : tabClass.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 4
                    && p[0] == tabTypeClass
                    && p[2] == List.class
                    && p[3] == int.class) {
                return c;
            }
        }
        return null;
    }
}
