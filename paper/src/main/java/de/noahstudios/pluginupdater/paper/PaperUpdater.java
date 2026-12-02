package de.noahstudios.pluginupdater.paper;

import de.noahstudios.pluginupdater.UpdaterCore;
import de.noahstudios.pluginupdater.UpdaterCore.Result;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PaperUpdater extends JavaPlugin implements Listener, TabExecutor {

    private static final String PERM_NOTIFY = "pluginupdater.notify";
    private static final String PERM_ADMIN = "pluginupdater.admin";

    private UpdaterCore core;
    private BukkitTask task;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<String> needsRestart = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Path pluginsDir = getDataFolder().getParentFile().toPath();
        core = new UpdaterCore(pluginsDir, getDataFolder().toPath(),
                getConfig().getInt("download-timeout-seconds", 60), msg -> getLogger().info(msg));

        // Reste eines frueheren Laufs einspielen (z. B. nach einem Absturz)
        core.applyPending(updateDir()).forEach(m -> getLogger().info(m));
        needsRestart.addAll(core.pendingNames());

        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand cmd = getCommand("pluginupdater");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        schedule();
    }

    @Override
    public void onDisable() {
        if (task != null) {
            task.cancel();
        }
        if (core != null) {
            try {
                core.applyPending(updateDir()).forEach(m -> getLogger().info(m));
            } catch (Exception e) {
                getLogger().warning("Austausch beim Herunterfahren fehlgeschlagen: " + e.getMessage());
            }
        }
    }

    private Path updateDir() {
        return getServer().getUpdateFolderFile().toPath();
    }

    // ------------------------------------------------------------ Planung

    private void schedule() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        long period = getConfig().getLong("check-interval-minutes", 60) * 60L * 20L;
        boolean onStart = getConfig().getBoolean("check-on-startup", true);
        long delay = onStart ? 20L * 15L : (period > 0 ? period : -1L);
        if (delay < 0) {
            return;
        }
        if (period > 0) {
            task = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::runCheck, delay, period);
        } else {
            task = Bukkit.getScheduler().runTaskLaterAsynchronously(this, this::runCheck, delay);
        }
    }

    private Map<String, String> readSources() {
        Map<String, String> out = new LinkedHashMap<>();
        ConfigurationSection sec = getConfig().getConfigurationSection("plugins");
        if (sec == null) {
            return out;
        }
        for (String key : sec.getKeys(false)) {
            String url = sec.getString(key);
            if (url != null && !url.isBlank()) {
                out.put(key, url.trim());
            }
        }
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
            List<Result> results = core.checkAll(sources);
            if (isEnabled()) {
                Bukkit.getScheduler().runTask(this, () -> report(results));
            }
        } catch (Exception e) {
            getLogger().warning("Update-Pruefung fehlgeschlagen: " + e.getMessage());
        } finally {
            running.set(false);
        }
    }

    // ------------------------------------------------------------ Meldungen

    private void report(List<Result> results) {
        boolean notifyFailures = getConfig().getBoolean("notify-failures", true);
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
        String text = getConfig().getString("messages." + key, "&7{plugin}: " + key);
        return text.replace("{plugin}", r.name()).replace("{error}", r.message() == null ? "" : r.message());
    }

    private Component format(String text) {
        String prefix = getConfig().getString("messages.prefix", "");
        return LegacyComponentSerializer.legacyAmpersand().deserialize(prefix + text);
    }

    private void notifyAdmins(String text) {
        Component c = format(text);
        getServer().getConsoleSender().sendMessage(c);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission(PERM_NOTIFY)) {
                p.sendMessage(c);
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!p.hasPermission(PERM_NOTIFY) || needsRestart.isEmpty()) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline() && !needsRestart.isEmpty()) {
                String text = getConfig().getString("messages.pending-join", "&7{count} Updates warten: &e{plugins}")
                        .replace("{count}", String.valueOf(needsRestart.size()))
                        .replace("{plugins}", String.join(", ", needsRestart));
                p.sendMessage(format(text));
            }
        }, 60L);
    }

    // ------------------------------------------------------------ Befehl

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] args) {
        if (!s.hasPermission(PERM_ADMIN)) {
            s.sendMessage(format("&cKeine Berechtigung."));
            return true;
        }
        String sub = args.length == 0 ? "list" : args[0].toLowerCase();
        switch (sub) {
            case "check" -> {
                s.sendMessage(format("&7Pruefe auf Updates ..."));
                Bukkit.getScheduler().runTaskAsynchronously(this, this::runCheck);
            }
            case "reload" -> {
                reloadConfig();
                schedule();
                s.sendMessage(format("&aConfig neu geladen."));
            }
            default -> {
                Map<String, String> src = readSources();
                Set<String> pending = core.pendingNames();
                s.sendMessage(format("&7Eintraege: &e" + src.size() + " &7| wartet auf Neustart: &e" + pending.size()));
                src.forEach((n, u) -> s.sendMessage(format("&8- &f" + n + " &8-> &7" + u
                        + (pending.contains(n) ? " &e(Update bereit)" : ""))));
                s.sendMessage(format("&7/" + label + " check &8| &7/" + label + " reload"));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1 && s.hasPermission(PERM_ADMIN)) {
            for (String o : List.of("check", "reload", "list")) {
                if (o.startsWith(args[0].toLowerCase())) {
                    out.add(o);
                }
            }
        }
        return out;
    }
}
