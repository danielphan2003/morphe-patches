package app.danielphan2003.patches.zalo;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.Map;

/** Helpers for disabling Firebase measurement manifest flags and returning a zero Advertising ID. */
@SuppressWarnings("unused")
public final class TelemetryHooks {
    private static final String ZERO_ID = "00000000-0000-0000-0000-000000000000";
    private static final Map<String, Boolean> MEASUREMENT_FLAGS = new HashMap<>();
    private static volatile Object cachedZeroAdInfo;

    static {
        MEASUREMENT_FLAGS.put("firebase_analytics_collection_deactivated", Boolean.TRUE);
        MEASUREMENT_FLAGS.put("firebase_analytics_collection_enabled", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_adid_collection_enabled", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_ssaid_collection_enabled", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_default_allow_ad_personalization_signals", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_default_allow_ad_user_data", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_default_allow_analytics_storage", Boolean.FALSE);
        MEASUREMENT_FLAGS.put("google_analytics_default_allow_ad_storage", Boolean.FALSE);
    }

    private TelemetryHooks() {
    }

    public static Boolean overrideMeasurementFlag(String key) {
        return key == null ? null : MEASUREMENT_FLAGS.get(key);
    }

    public static Object zeroAdvertisingIdInfo(Class<?> infoClass) {
        Object cached = cachedZeroAdInfo;
        if (cached != null) {
            return cached;
        }
        try {
            Constructor<?> ctor = infoClass.getDeclaredConstructor(String.class, boolean.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance(ZERO_ID, Boolean.TRUE);
            cachedZeroAdInfo = instance;
            return instance;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
