package de.noahstudios.pluginupdater;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Gemeinsame Logik fuer Paper und Velocity:
 * laedt JARs von URLs, benennt sie nach dem Listennamen (Name.jar) und ersetzt die alten Dateien.
 */
public final class UpdaterCore {

    public enum Status { INSTALLED, UPDATED, UNCHANGED, FAILED }

    public record Result(String name, Status status, String message) {}

    private static final Pattern YML_NAME = Pattern.compile("(?m)^name:\\s*['\"]?([^'\"\\r\\n#]+?)['\"]?\\s*$");
    private static final Pattern JSON_ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JSON_NAME = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");

    private static final String HASH = "hash.";
    private static final String PENDING = "pending.";

    private final Path pluginsDir;
    private final Path stagingDir;
    private final Path stateFile;
    private final Consumer<String> log;
    private final HttpClient http;
    private final int timeoutSeconds;
    private final Properties state = new Properties();

    public UpdaterCore(Path pluginsDir, Path dataDir, int timeoutSeconds, Consumer<String> log) {
        this.pluginsDir = pluginsDir;
        this.stagingDir = dataDir.resolve("staging");
        this.stateFile = dataDir.resolve("state.properties");
        this.timeoutSeconds = Math.max(5, timeoutSeconds);
        this.log = log;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
        try {
            Files.createDirectories(stagingDir);
            if (Files.exists(stateFile)) {
                try (InputStream in = Files.newInputStream(stateFile)) {
                    state.load(in);
                }
            }
        } catch (IOException e) {
            log.accept("State konnte nicht geladen werden: " + e.getMessage());
        }
    }

    /** Namen der Plugins, deren Update auf einen Neustart wartet. */
    public synchronized Set<String> pendingNames() {
        Set<String> out = new TreeSet<>();
        for (String key : state.stringPropertyNames()) {
            if (key.startsWith(PENDING)) {
                out.add(key.substring(PENDING.length()));
            }
        }
        return out;
    }

    /** Prueft alle Eintraege (Name -> URL), laedt neue Versionen und legt sie bereit. */
    public synchronized List<Result> checkAll(Map<String, String> sources) {
        List<Result> out = new ArrayList<>();
        Map<String, List<Path>> index;
        try {
            index = indexInstalled(sources.keySet());
        } catch (IOException e) {
            index = new HashMap<>();
            log.accept("Plugin-Ordner konnte nicht gelesen werden: " + e.getMessage());
        }
        for (Map.Entry<String, String> e : sources.entrySet()) {
            String name = e.getKey();
            try {
                out.add(check(name, e.getValue(), index.getOrDefault(name, List.of())));
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                log.accept(name + ": " + msg);
                out.add(new Result(name, Status.FAILED, msg));
            }
        }
        saveState();
        return out;
    }

    private Result check(String name, String rawUrl, List<Path> installed) throws Exception {
        String url = rawUrl.trim();
        if (!url.regionMatches(true, 0, "http://", 0, 7) && !url.regionMatches(true, 0, "https://", 0, 8)) {
            url = "https://" + url;
        }
        String safe = safe(name);
        Path part = stagingDir.resolve(safe + ".jar.part");
        String newHash = download(url, part);

        Path target = pluginsDir.resolve(safe + ".jar");
        boolean exists = !installed.isEmpty() || Files.exists(target);

        if (exists) {
            boolean same = newHash.equals(state.getProperty(HASH + name));
            if (!same) {
                List<Path> files = new ArrayList<>(installed);
                if (files.isEmpty()) {
                    files.add(target);
                }
                for (Path p : files) {
                    if (newHash.equals(sha256(p))) {
                        same = true;
                        break;
                    }
                }
            }
            if (same) {
                Files.deleteIfExists(part);
                return new Result(name, Status.UNCHANGED, "aktuell");
            }
        }

        Path staged = stagingDir.resolve(safe + ".jar");
        Files.move(part, staged, StandardCopyOption.REPLACE_EXISTING);
        state.setProperty(HASH + name, newHash);

        if (!exists) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
            log.accept(name + " neu installiert als " + target.getFileName());
            return new Result(name, Status.INSTALLED, target.getFileName().toString());
        }

        String olds = installed.stream().map(p -> p.getFileName().toString()).collect(Collectors.joining("|"));
        state.setProperty(PENDING + name, olds);
        log.accept(name + ": neue Version heruntergeladen, wird beim Herunterfahren eingespielt");
        return new Result(name, Status.UPDATED, "neue Version bereit");
    }

    /**
     * Spielt bereitgelegte Updates ein (alte Datei loeschen, Name.jar schreiben).
     * Ist die Datei gesperrt (z. B. Windows) und fallbackDir gesetzt, wird dorthin kopiert
     * (Paper: plugins/update, wird beim naechsten Start eingespielt).
     */
    public synchronized List<String> applyPending(Path fallbackDir) {
        List<String> msgs = new ArrayList<>();
        for (String key : new ArrayList<>(state.stringPropertyNames())) {
            if (!key.startsWith(PENDING)) {
                continue;
            }
            String name = key.substring(PENDING.length());
            String safe = safe(name);
            Path staged = stagingDir.resolve(safe + ".jar");
            if (!Files.exists(staged)) {
                state.remove(key);
                continue;
            }
            Path target = pluginsDir.resolve(safe + ".jar");
            List<String> olds = Arrays.stream(state.getProperty(key, "").split("\\|"))
                    .filter(s -> !s.isBlank()).toList();
            try {
                for (String old : olds) {
                    Path p = pluginsDir.resolve(old);
                    if (!p.equals(target)) {
                        Files.deleteIfExists(p);
                    }
                }
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
                state.remove(key);
                msgs.add(name + " ersetzt -> " + target.getFileName());
            } catch (IOException ex) {
                if (fallbackDir != null) {
                    try {
                        Files.createDirectories(fallbackDir);
                        String keep = olds.isEmpty() ? safe + ".jar" : olds.get(0);
                        Files.copy(staged, fallbackDir.resolve(keep), StandardCopyOption.REPLACE_EXISTING);
                        Files.deleteIfExists(staged);
                        state.remove(key);
                        msgs.add(name + " liegt im Update-Ordner (wird beim naechsten Start eingespielt)");
                    } catch (IOException ex2) {
                        msgs.add(name + ": Austausch fehlgeschlagen: " + ex2.getMessage());
                    }
                } else {
                    msgs.add(name + ": Datei gesperrt, Austausch wird beim naechsten Start erneut versucht");
                }
            }
        }
        saveState();
        return msgs;
    }

    // ------------------------------------------------------------------ intern

    private String download(String url, Path dest) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", "PluginUpdater/1.0 (Noah Studios)")
                .GET().build();
        HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream body = res.body()) {
            if (res.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + res.statusCode());
            }
            try (InputStream in = new DigestInputStream(body, md);
                 OutputStream out = Files.newOutputStream(dest)) {
                in.transferTo(out);
            }
        }
        byte[] head = new byte[2];
        try (InputStream in = Files.newInputStream(dest)) {
            if (in.read(head) < 2 || head[0] != 'P' || head[1] != 'K') {
                Files.deleteIfExists(dest);
                throw new IOException("Antwort ist keine JAR-Datei (Link fuehrt evtl. auf eine Webseite)");
            }
        }
        return hex(md.digest());
    }

    private Map<String, List<Path>> indexInstalled(Collection<String> names) throws IOException {
        Map<String, List<Path>> res = new HashMap<>();
        if (!Files.isDirectory(pluginsDir)) {
            return res;
        }
        List<Path> jars;
        try (var s = Files.list(pluginsDir)) {
            jars = s.filter(p -> Files.isRegularFile(p)
                    && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList();
        }
        for (Path jar : jars) {
            Set<String> ids = readIds(jar);
            String file = jar.getFileName().toString();
            for (String name : names) {
                if (ids.contains(name.toLowerCase(Locale.ROOT)) || file.equalsIgnoreCase(safe(name) + ".jar")) {
                    res.computeIfAbsent(name, k -> new ArrayList<>()).add(jar);
                }
            }
        }
        return res;
    }

    private Set<String> readIds(Path jar) {
        Set<String> ids = new HashSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            for (String entry : List.of("paper-plugin.yml", "plugin.yml")) {
                String txt = readEntry(zf, entry);
                if (txt != null) {
                    Matcher m = YML_NAME.matcher(txt);
                    if (m.find()) {
                        ids.add(m.group(1).trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            String json = readEntry(zf, "velocity-plugin.json");
            if (json != null) {
                Matcher id = JSON_ID.matcher(json);
                if (id.find()) {
                    ids.add(id.group(1).trim().toLowerCase(Locale.ROOT));
                }
                Matcher nm = JSON_NAME.matcher(json);
                if (nm.find()) {
                    ids.add(nm.group(1).trim().toLowerCase(Locale.ROOT));
                }
            }
        } catch (IOException ignored) {
            // kaputte/fremde JAR: ignorieren
        }
        return ids;
    }

    private static String readEntry(ZipFile zf, String name) throws IOException {
        ZipEntry ze = zf.getEntry(name);
        if (ze == null) {
            return null;
        }
        try (InputStream in = zf.getInputStream(ze)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void saveState() {
        try (OutputStream out = Files.newOutputStream(stateFile)) {
            state.store(out, "PluginUpdater state - nicht von Hand aendern");
        } catch (IOException e) {
            log.accept("State konnte nicht gespeichert werden: " + e.getMessage());
        }
    }

    private static String sha256(Path p) {
        try (InputStream in = Files.newInputStream(p)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return hex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private static String safe(String name) {
        return name.replaceAll("[^A-Za-z0-9._ -]", "_");
    }
}
