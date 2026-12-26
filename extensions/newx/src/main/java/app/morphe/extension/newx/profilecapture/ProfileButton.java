/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.Activity;
import android.content.Context;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.newx.utils.NewXUtils;
import app.morphe.extension.newx.utils.ToStringParser;
import app.morphe.extension.shared.Utils;

/** The download button of profiles: next to Share in the header, and below Share in the menu. */
public final class ProfileButton {
    private static final String LABEL = "Download profile";

    private static Object event;

    private ProfileButton() {
    }

    // region Changed during patching

    /** The interface of the click events of a profile. */
    private static Class<?> eventType() {
        return null;
    }

    /** Creates a button or menu item of a profile. */
    private static Object createItem(String text, Object clickEvent) {
        return null;
    }

    /** Turns a list into the list type the profile uses. */
    private static Object toProfileList(Iterable<?> items) {
        return null;
    }

    // endregion

    private static synchronized Object event() {
        if (event != null) return event;
        Class<?> type = eventType();
        if (type == null) return null;
        InvocationHandler handler = (proxy, method, arguments) -> {
            switch (method.getName()) {
                case "equals":
                    return arguments[0] == proxy;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "ProfileCapture";
                default:
                    return null;
            }
        };
        return event = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    /** Injection point. The small buttons of a profile header, where Share is the last one. */
    public static Object headerButtons(Object buttons) {
        return add(buttons, false);
    }

    /** Injection point. The items of the menu of a profile. */
    public static Object menuItems(Object items) {
        return add(items, true);
    }

    private static Object add(Object source, boolean menu) {
        try {
            if (!(source instanceof Collection) || !CapturePrefs.enabled(Utils.getContext())) return source;
            // An empty row belongs to an account that cannot be opened, such as one that blocks you.
            if (((Collection<?>) source).isEmpty()) return source;
            Object event = event();
            Object item = event == null ? null : createItem(LABEL, event);
            if (item == null) return source;
            List<Object> items = new ArrayList<>((Collection<?>) source);
            for (Object existing : items) if (String.valueOf(existing).contains("text=" + LABEL + ",")) return source;
            int position = items.size();
            if (menu) {
                int share = shareIndex(items);
                position = share < 0 ? 0 : share + 1;
            }
            items.add(position, item);
            Object result = toProfileList(items);
            return result == null ? source : result;
        } catch (Throwable ex) {
            CaptureLog.e("BUTTON", "Not added", ex);
            return source;
        }
    }

    private static int shareIndex(List<Object> items) {
        Context context = Utils.getContext();
        int id = context.getResources().getIdentifier("profile_menu_item_share", "string", context.getPackageName());
        if (id == 0) return -1;
        // "Share {user} via…": the part before or after the name is the same for every profile.
        String[] parts = context.getString(id).split("\\{user\\}", -1);
        String longest = "";
        for (String part : parts) if (part.trim().length() > longest.length()) longest = part.trim();
        if (longest.isEmpty()) return -1;
        for (int i = 0; i < items.size(); i++) {
            String text = String.valueOf(items.get(i));
            int end = text.indexOf(", icon=");
            if (end > 0 && text.substring(0, end).contains(longest)) return i;
        }
        return -1;
    }

    /** Injection point. Returns whether the click was on the button added here. */
    public static boolean onEvent(Object clicked, Object user) {
        if (clicked == null || clicked != event) return false;
        try {
            open(user);
        } catch (Throwable ex) {
            CaptureLog.e("BUTTON", "Cannot open", ex);
            Utils.showToastLong("Profile capture could not open. See the log in Piko settings");
        }
        return true;
    }

    private static void open(Object user) {
        String text = String.valueOf(user);
        String id = ToStringParser.fieldValue(text, "id");
        String screenName = ToStringParser.fieldValue(text, "screenName");
        // A name can hold any character, so it ends where the next field starts.
        Matcher name = Pattern.compile(", name=(.*?), verifiedType=", Pattern.DOTALL).matcher(text);
        Matcher count = Pattern.compile(", tweetCounts=(\\d+)").matcher(text);
        Matcher locked = Pattern.compile(", isProtected=(true|false), profileBackgroundPhotoUrl=").matcher(text);
        if (id == null || !id.matches("\\d+") || screenName == null || !screenName.matches("\\w{1,20}")) {
            throw new IllegalStateException("Unknown profile: " + text.substring(0, Math.min(80, text.length())));
        }
        Activity activity = NewXUtils.findUsableActivity(null);
        if (activity == null) throw new IllegalStateException("No activity");
        CaptureLog.i("BUTTON", "@" + screenName);
        CaptureSheet.show(activity, new CaptureSheet.Profile(id, screenName, name.find() ? name.group(1) : screenName,
                count.find() ? Long.parseLong(count.group(1)) : 0, locked.find() && locked.group(1).equals("true")));
    }
}
