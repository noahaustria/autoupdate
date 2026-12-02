package de.noahstudios.pluginupdater.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import de.noahstudios.pluginupdater.UpdaterCore;
import de.noahstudios.pluginupdater.UpdaterCore.Result;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Plugin(id = "pluginupdater", name = "PluginUpdater", version = "1.0.0", authors = {"Noah Studios"},
        description = "Laedt Plugins von eigenen Links, benennt sie um und ersetzt alte Versionen.")
public final class VelocityUpdater {

    private static final String PERM_NOTIFY = "pluginupdater.notify";
    private static final String PERM_ADMIN = "pluginupdater.admin";

    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDir;

    private SimpleConfig config;
    private UpdaterCore core;
    private ScheduledTask task;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<String> needsRestart = ConcurrentHashMap.newKeySet();

    @Inject
    public VelocityUpdater(ProxyServer server, Logger logger, @DataDirectory Path dataDir) {
        this.server = server;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent e) {
        try {
            Files.createDirectories(dataDir);
            Path cfgFile = dataDir.resolve("config.yml");
            if (!Files.exists(cfgFile)) {
                try (InputStream in = getClass().getResourceAsStream("/config.yml")) {
                    if (in != null) {
                        Files.copy(in, cfgFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            config = SimpleConfig.load(cfgFile);
        } catch (IOException ex) {
            logger.error("Config konnte nicht geladen werden", ex);
            return;
        }
        core = new UpdaterCore(dataDir.getParent(), dataDir, config.getInt("download-timeout-seconds", 60),
                logger::info);
        core.applyPending(null).forEach(logger::info);
        needsRestart.addAll(core.pendingNames());

        CommandMeta meta = server.getCommandManager().metaBuilder("vupdater").plugin(this).build();
        server.getCommandManager().register(meta, new Cmd());
        schedule();
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent e) {
        if (task != null) {
            task.cancel();
        }
        if (core != null) {
            try {
                core.applyPending(null).forEach(logger::info);
            } catch (Exception ex) {
                logger.warn("Austausch beim Herunterfahren fehlgeschlagen: {}", ex.getMessage());
            }
        }
    }

    @Subscribe(order = PostOrder.LATE)
    public void onJoin(PostLoginEvent e) {
        Player p = e.getPlayer();
        if (needsRestart.isEmpty() || !isNotifyTarget(p)) {
            return;
        }
        server.getScheduler().buildTask(this, () -> {
            if (p.isActive() && !needsRestart.isEmpty()) {
                String text = config.section("messages").getOrDefault("pending-join",
                                "&7{count} Updates warten: &e{plugins}")
                        .replace("{count}", String.valueOf(needsRestart.size()))
                        .replace("{plugins}", String.join(", ", needsRestart));
                p.sendMessage(format(text));
            }
        }).delay(3, TimeUnit.SECONDS).schedule();
    }

    // ------------------------------------------------------------ Planung

    private void schedule() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        int minutes = config.getInt("check-interval-minutes", 60);
        boolean onStart = config.getBoolean("check-on-startup", true);
        long delaySeconds = onStart ? 15 : (minutes > 0 ? minutes * 60L : -1);
        if (delaySeconds < 0) {
            return;
        }
        var builder = server.getScheduler().buildTask(this, this::runCheck).delay(delaySeconds, TimeUnit.SECONDS);
        if (minutes > 0) {
            builder.repeat(minutes, TimeUnit.MINUTES);
        }
        task = builder.schedule();
    }

    private Map<String, String> readSources() {
        Map<String, String> out = new LinkedHashMap<>();
        config.section("plugins").forEach((k, v) -> {
            if (!v.isBlank()) {
                out.put(k, v.trim());
            }
        });
        return out;
    }

    private void runCheck() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            Map<String, String> sources = readSources();
            if (sources.isEmpty()) {
                return;
            }
            report(core.checkAll(sources));
        } catch (Exception e) {
            logger.warn("Update-Pruefung fehlgeschlagen: {}", e.getMessage());
        } finally {
            running.set(false);
        }
    }

    // ------------------------------------------------------------ Meldungen

    private void report(List<Result> results) {
        boolean notifyFailures = config.getBoolean("notify-failures", true);
        for (Result r : results) {
            switch (r.status()) {
                case INSTALLED -> {
                    needsRestart.add(r.name());
                    notifyAdmins(msg("installed", r));
                }
                case UPDATED -> {
                    needsRestart.add(r.name());
                    notifyAdmins(msg("updated", r));
                }
                case FAILED -> {
                    if (notifyFailures) {
                        notifyAdmins(msg("failed", r));
                    }
                }
                default -> { }
            }
        }
    }

    private String msg(String key, Result r) {
        String text = config.section("messages").getOrDefault(key, "&7{plugin}: " + key);
        return text.replace("{plugin}", r.name()).replace("{error}", r.message() == null ? "" : r.message());
    }

    private Component format(String text) {
        String prefix = config.section("messages").getOrDefault("prefix", "");
        return LegacyComponentSerializer.legacyAmpersand().deserialize(prefix + text);
    }

    private boolean isNotifyTarget(Player p) {
        if (p.hasPermission(PERM_NOTIFY)) {
            return true;
        }
        for (String n : config.getString("notify-players", "").split(",")) {
            if (!n.isBlank() && n.strip().equalsIgnoreCase(p.getUsername())) {
                return true;
            }
        }
        return false;
    }

    private void notifyAdmins(String text) {
        Component c = format(text);
        server.getConsoleCommandSource().sendMessage(c);
        for (Player p : server.getAllPlayers()) {
            if (isNotifyTarget(p)) {
                p.sendMessage(c);
            }
        }
    }

    // ------------------------------------------------------------ Befehl

    private final class Cmd implements SimpleCommand {
        @Override
        public void execute(Invocation inv) {
            CommandSource s = inv.source();
            String[] args = inv.arguments();
            String sub = args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
            switch (sub) {
                case "check" -> {
                    s.sendMessage(format("&7Pruefe auf Updates ..."));
                    server.getScheduler().buildTask(VelocityUpdater.this, VelocityUpdater.this::runCheck).schedule();
                }
                case "reload" -> {
                    try {
                        config = SimpleConfig.load(dataDir.resolve("config.yml"));
                        schedule();
                        s.sendMessage(format("&aConfig neu geladen."));
                    } catch (IOException ex) {
                        s.sendMessage(format("&cConfig konnte nicht geladen werden: " + ex.getMessage()));
                    }
                }
                default -> {
                    Map<String, String> src = readSources();
                    Set<String> pending = core.pendingNames();
                    s.sendMessage(format("&7Eintraege: &e" + src.size() + " &7| wartet auf Neustart: &e" + pending.size()));
                    src.forEach((n, u) -> s.sendMessage(format("&8- &f" + n + " &8-> &7" + u
                            + (pending.contains(n) ? " &e(Update bereit)" : ""))));
                    s.sendMessage(format("&7/vupdater check &8| &7/vupdater reload"));
                }
            }
        }

        @Override
        public boolean hasPermission(Invocation inv) {
            return inv.source().hasPermission(PERM_ADMIN);
        }

        @Override
        public List<String> suggest(Invocation inv) {
            List<String> out = new ArrayList<>();
            String[] a = inv.arguments();
            if (a.length <= 1) {
                String start = a.length == 0 ? "" : a[0].toLowerCase(Locale.ROOT);
                for (String o : List.of("check", "reload", "list")) {
                    if (o.startsWith(start)) {
                        out.add(o);
                    }
                }
            }
            return out;
        }
    }
}
