package app.danielphan2003.patches.zalo;

import android.content.Context;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps recalled messages from other people, stores their text in no_backup/zalo-xposed/recalled.tsv
 * (preserving existing data from zalo-xposed), and prefixes them with a recalled marker.
 */
@SuppressWarnings("unused")
public final class RecallHooks {
    private static final String VI_PREFIX = "[Đã thu hồi] ";
    private static final String EN_PREFIX = "[Recalled] ";
    private static final int STORE_LIMIT = 20_000;

    private static volatile File storeFile;
    private static LinkedHashMap<String, Entry> entries;

    private static volatile Class<?> messageClass;
    private static volatile String textFieldName;
    private static volatile String idFieldName;
    private static volatile String isMineMethodName;

    private static final Map<Class<?>, Field> PAYLOAD_MSG_FIELD = new ConcurrentHashMap<>();
    private static volatile Field cachedTextField;
    private static volatile Field cachedIdField;
    private static volatile Method cachedIsMineMethod;

    private static final class Entry {
        final long time;
        final String text;

        Entry(long time, String text) {
            this.time = time;
            this.text = text;
        }
    }

    private RecallHooks() {
    }

    public static void init(Context context) {
        if (context == null || storeFile != null) {
            return;
        }
        try {
            String dataDir = context.getApplicationInfo().dataDir;
            if (dataDir != null && !dataDir.isEmpty()) {
                storeFile = new File(new File(dataDir, "no_backup/zalo-xposed"), "recalled.tsv");
            }
        } catch (Throwable ignored) {
        }
    }

    public static void configure(
        Class<?> msgClass,
        String textField,
        String idField,
        String isMineMethod
    ) {
        messageClass = msgClass;
        textFieldName = textField;
        idFieldName = idField;
        isMineMethodName = isMineMethod;
    }

    /**
     * Called at the start of the recall apply use case. Returns true to swallow the recall
     * (keeping the message and marking it), or false to let Zalo proceed (e.g. own messages).
     */
    public static boolean handleRecall(Object payload) {
        Class<?> msgCls = messageClass;
        if (payload == null || msgCls == null) {
            return false;
        }
        try {
            Object message = extractMessage(payload, msgCls);
            if (message == null) {
                return false;
            }
            Field idField = getIdField(msgCls);
            Object idObj = idField.get(message);
            String key = idObj == null ? null : idObj.toString();
            if (key == null || key.isEmpty()) {
                return false;
            }
            Method isMine = getIsMineMethod(msgCls);
            Object mine = isMine.invoke(message);
            if (Boolean.TRUE.equals(mine)) {
                return false;
            }
            Field textField = getTextField(msgCls);
            Object rawText = textField.get(message);
            String text = rawText instanceof String ? (String) rawText : "";
            put(key, text);
            if (!text.isEmpty()) {
                textField.set(message, mark(text, Locale.getDefault()));
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Called before returning a built message so recalled messages stay marked after reload. */
    public static void onMessageBuilt(Object message) {
        if (message == null || isEmpty()) {
            return;
        }
        try {
            Class<?> cls = message.getClass();
            Field idField = getIdField(cls);
            Object idObj = idField.get(message);
            String key = idObj == null ? null : idObj.toString();
            if (key == null || key.isEmpty()) {
                return;
            }
            String original = get(key);
            if (original == null) {
                return;
            }
            Field textField = getTextField(cls);
            Object rawCurrent = textField.get(message);
            String current = rawCurrent instanceof String ? (String) rawCurrent : "";
            String base = current.isEmpty() ? original : current;
            if (!base.isEmpty()) {
                textField.set(message, mark(base, Locale.getDefault()));
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object extractMessage(Object payload, Class<?> msgCls) throws IllegalAccessException {
        if (msgCls.isInstance(payload)) {
            return payload;
        }
        Class<?> payloadClass = payload.getClass();
        Field cached = PAYLOAD_MSG_FIELD.get(payloadClass);
        if (cached != null) {
            Object val = cached.get(payload);
            return msgCls.isInstance(val) ? val : null;
        }
        for (Class<?> c = payloadClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                f.setAccessible(true);
                Object val = f.get(payload);
                if (msgCls.isInstance(val)) {
                    PAYLOAD_MSG_FIELD.put(payloadClass, f);
                    return val;
                }
            }
        }
        return null;
    }

    private static Field getTextField(Class<?> cls) throws NoSuchFieldException {
        Field f = cachedTextField;
        if (f != null && f.getDeclaringClass().isAssignableFrom(cls)) {
            return f;
        }
        f = findField(cls, textFieldName);
        cachedTextField = f;
        return f;
    }

    private static Field getIdField(Class<?> cls) throws NoSuchFieldException {
        Field f = cachedIdField;
        if (f != null && f.getDeclaringClass().isAssignableFrom(cls)) {
            return f;
        }
        f = findField(cls, idFieldName);
        cachedIdField = f;
        return f;
    }

    private static Method getIsMineMethod(Class<?> cls) throws NoSuchMethodException {
        Method m = cachedIsMineMethod;
        if (m != null && m.getDeclaringClass().isAssignableFrom(cls)) {
            return m;
        }
        String name = isMineMethodName;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                cachedIsMineMethod = m;
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(cls.getName() + "." + name + "()");
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(cls.getName() + "." + name);
    }

    private static String mark(String text, Locale locale) {
        if (text.startsWith(VI_PREFIX) || text.startsWith(EN_PREFIX)) {
            return text;
        }
        String prefix = (locale != null && "vi".equals(locale.getLanguage())) ? VI_PREFIX : EN_PREFIX;
        return prefix + text;
    }

    private static synchronized boolean isEmpty() {
        return load().isEmpty();
    }

    private static synchronized String get(String key) {
        Entry e = load().get(key);
        return e == null ? null : e.text;
    }

    private static synchronized void put(String key, String text) {
        LinkedHashMap<String, Entry> map = load();
        Entry prev = map.get(key);
        if (prev != null && text.equals(prev.text)) {
            return;
        }
        Entry entry = new Entry(System.currentTimeMillis(), text);
        map.put(key, entry);
        if (map.size() > STORE_LIMIT) {
            int drop = map.size() - STORE_LIMIT;
            Iterator<String> it = map.keySet().iterator();
            for (int i = 0; i < drop && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
            rewrite(map);
        } else {
            append(key, entry);
        }
    }

    private static LinkedHashMap<String, Entry> load() {
        if (entries != null) {
            return entries;
        }
        LinkedHashMap<String, Entry> map = new LinkedHashMap<>();
        File file = storeFile;
        if (file != null && file.isFile()) {
            try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)
            )) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] parts = line.split("\t", -1);
                    if (parts.length == 3) {
                        String key = unescape(parts[0]);
                        long time = 0L;
                        try {
                            time = Long.parseLong(parts[1]);
                        } catch (NumberFormatException ignored) {
                        }
                        map.remove(key);
                        map.put(key, new Entry(time, unescape(parts[2])));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        entries = map;
        return map;
    }

    private static String formatLine(String key, Entry e) {
        return escape(key) + "\t" + e.time + "\t" + escape(e.text) + "\n";
    }

    private static void append(String key, Entry e) {
        File file = storeFile;
        if (file == null) {
            return;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(file, true), StandardCharsets.UTF_8
            )) {
                w.write(formatLine(key, e));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void rewrite(Map<String, Entry> map) {
        File file = storeFile;
        if (file == null) {
            return;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            File tmp = new File(parent, file.getName() + ".tmp");
            try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(tmp, false), StandardCharsets.UTF_8
            )) {
                for (Map.Entry<String, Entry> me : map.entrySet()) {
                    w.write(formatLine(me.getKey(), me.getValue()));
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c != '\\' || i == s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(i++);
            if (n == 't') {
                sb.append('\t');
            } else if (n == 'n') {
                sb.append('\n');
            } else if (n == 'r') {
                sb.append('\r');
            } else {
                sb.append(n);
            }
        }
        return sb.toString();
    }
}
