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
 * ({@code com.x.profile.<obf>.emit}); the tab type (the {@code Favorites} constant of the profile
 * tab-type enum), its navigation route and its timeline loader all still exist. The patched builder
 * calls {@link #appendIfEnabled} with the finished tab list and the profile's user id, and this adds
 * a Favorites tab so the user's own likes appear on their profile again (other users' likes stay
 * private / empty server-side).
 * <p>
 * The obfuscated class names of the ProfileTab holder and the tab-type enum are reshuffled by R8 on
 * every app version. To avoid hardcoding them, the classes are derived at runtime from an existing
 * tab already in the list: its class is the ProfileTab holder, and its 4-argument constructor's first
 * parameter is the tab-type enum. Only the enum constant name ("Favorites") is stable and literal.
 * All reflection is wrapped so any mismatch simply returns the list unchanged — the tab bar is never
 * broken by this.
 */
public final class ProfileLikesTab {

    private static final String SETTING = "newx.appearance.profile_likes_tab";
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
            if (tabs == null || tabs.isEmpty() || userId == null) {
                return tabs;
            }
            if (!SettingsRegistry.getBooleanOrDefault(SETTING, true)) {
                return tabs;
            }

            // Derive the ProfileTab holder class from an existing tab, and the tab-type enum from
            // that class's 4-argument constructor (tabType, userId, subTabs, argMask).
            Object sample = firstNonNull(tabs);
            if (sample == null) {
                return tabs;
            }
            Class<?> tabClass = sample.getClass();
            Constructor<?> ctor = findConstructor(tabClass);
            if (ctor == null) {
                return tabs;
            }
            Class<?> tabTypeClass = ctor.getParameterTypes()[0];

            Object favorites = Enum.valueOf((Class) tabTypeClass, FAVORITES);

            // Don't add a second Likes tab if this account already shows one.
            if (containsType(tabs, tabClass, tabTypeClass, favorites)) {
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

    private static Object firstNonNull(List tabs) {
        for (Object tab : tabs) {
            if (tab != null) {
                return tab;
            }
        }
        return null;
    }

    /** The ProfileTab constructor: (tabTypeEnum, userId, subTabs:List, argMask:int). */
    private static Constructor<?> findConstructor(Class<?> tabClass) {
        for (Constructor<?> c : tabClass.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 4 && p[0].isEnum() && p[2] == List.class && p[3] == int.class) {
                return c;
            }
        }
        return null;
    }

    private static boolean containsType(List tabs, Class<?> tabClass, Class<?> tabTypeClass, Object favorites) {
        try {
            Field typeField = null;
            for (Field f : tabClass.getDeclaredFields()) {
                if (f.getType() == tabTypeClass) {
                    typeField = f;
                    typeField.setAccessible(true);
                    break;
                }
            }
            if (typeField == null) {
                return false;
            }
            for (Object tab : tabs) {
                if (tab != null && favorites.equals(typeField.get(tab))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // If we can't tell, fall through and allow the add.
        }
        return false;
    }
}
