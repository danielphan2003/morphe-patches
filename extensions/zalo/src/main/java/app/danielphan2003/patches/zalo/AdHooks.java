package app.danielphan2003.patches.zalo;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Helpers for feed JSON sponsored detection, remote ad slot config keys, and video ad lists. */
@SuppressWarnings("unused")
public final class AdHooks {
    private static final Set<String> AD_KEYS =
        new HashSet<>(Arrays.asList("track_ads", "adsUrl", "adsData", "adsAction"));
    private static final Set<String> AD_SLOT_CONFIG_KEYS =
        new HashSet<>(Arrays.asList("social@story@story_ads@enable", "community.community_ads.enable"));
    private static final int MAX_DEPTH = 4;

    private AdHooks() {
    }

    public static boolean keepFeedItem(boolean originalResult, JSONObject item) {
        if (!originalResult || item == null) {
            return originalResult;
        }
        return !isSponsored(item);
    }

    public static boolean isSponsored(JSONObject item) {
        return item != null && hasAdKey(item, 0);
    }

    public static boolean isBlockedAdSlotKey(String key) {
        return key != null && AD_SLOT_CONFIG_KEYS.contains(key);
    }

    /** Empties the lists an ads response holds, directly or one object deep (its section). */
    public static void emptyNestedLists(Object response) {
        if (response == null) {
            return;
        }
        try {
            for (Field field : instanceFields(response.getClass())) {
                Object value = field.get(response);
                if (value == null) {
                    continue;
                }
                if (value instanceof List<?>) {
                    field.set(response, new ArrayList<>());
                    continue;
                }
                if (isPlatformType(value.getClass())) {
                    continue;
                }
                for (Field inner : instanceFields(value.getClass())) {
                    if (List.class.isAssignableFrom(inner.getType()) && inner.get(value) != null) {
                        inner.set(value, new ArrayList<>());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasAdKey(JSONObject obj, int depth) {
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = obj.opt(key);
            if (AD_KEYS.contains(key) && !isEmpty(value)) {
                return true;
            }
            if (depth < MAX_DEPTH && nestedHasAdKey(value, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean nestedHasAdKey(Object value, int depth) {
        if (value instanceof JSONObject) {
            return hasAdKey((JSONObject) value, depth);
        }
        if (value instanceof JSONArray) {
            return hasAdKey((JSONArray) value, depth);
        }
        return false;
    }

    private static boolean hasAdKey(JSONArray array, int depth) {
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (value instanceof JSONObject && hasAdKey((JSONObject) value, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmpty(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return true;
        }
        if (value instanceof String) {
            return ((String) value).isEmpty();
        }
        if (value instanceof JSONObject) {
            return ((JSONObject) value).length() == 0;
        }
        if (value instanceof JSONArray) {
            return ((JSONArray) value).length() == 0;
        }
        return false;
    }

    private static List<Field> instanceFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    out.add(f);
                }
            }
        }
        return out;
    }

    private static boolean isPlatformType(Class<?> cls) {
        String name = cls.getName();
        return name.startsWith("java.") || name.startsWith("kotlin.");
    }
}
