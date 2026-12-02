package de.noahstudios.pluginupdater.velocity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sehr kleiner Leser fuer die config.yml (nur "key: value" und eine Ebene "section:" + eingerueckte Eintraege).
 * Spart eine YAML-Abhaengigkeit, da Velocity keine mitliefert.
 */
final class SimpleConfig {

    private final Map<String, String> values = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> sections = new LinkedHashMap<>();

    static SimpleConfig load(Path file) throws IOException {
        SimpleConfig cfg = new SimpleConfig();
        String section = null;
        for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = raw.stripTrailing();
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = trimmed.substring(0, colon).strip();
            String rawValue = trimmed.substring(colon + 1).strip();
            String value = unquote(rawValue);
            boolean indented = Character.isWhitespace(line.charAt(0));
            if (indented && section != null) {
                cfg.sections.get(section).put(key, value);
            } else if (rawValue.isEmpty()) {
                section = key;
                cfg.sections.put(section, new LinkedHashMap<>());
            } else {
                section = null;
                cfg.values.put(key, value);
            }
        }
        return cfg;
    }

    private static String unquote(String v) {
        if (v.length() >= 2) {
            char a = v.charAt(0);
            char b = v.charAt(v.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) {
                return v.substring(1, v.length() - 1);
            }
        }
        return v;
    }

    String getString(String key, String def) {
        return values.getOrDefault(key, def);
    }

    int getInt(String key, int def) {
        try {
            return Integer.parseInt(values.getOrDefault(key, String.valueOf(def)).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    boolean getBoolean(String key, boolean def) {
        String v = values.get(key);
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    Map<String, String> section(String name) {
        return sections.getOrDefault(name, Map.of());
    }
}
