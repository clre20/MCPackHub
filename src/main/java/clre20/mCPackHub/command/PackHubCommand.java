package clre20.mCPackHub.command;

import clre20.mCPackHub.MCPackHub;
import clre20.mCPackHub.pack.PackHub;
import clre20.mCPackHub.pack.PlayerPacks;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** /mcpackhub（別名 /packhub、/mph）。 */
public final class PackHubCommand implements TabExecutor {

    private enum Sub {
        HELP("help", "mcpackhub.help"),
        STATUS("status", "mcpackhub.status"),
        MERGE("merge", "mcpackhub.merge"),
        RESEND("resend", "mcpackhub.resend"),
        RELOAD("reload", "mcpackhub.reload"),
        VERSION("version", "mcpackhub.version");

        final String name;
        final String permission;

        Sub(String name, String permission) {
            this.name = name;
            this.permission = permission;
        }

        static Sub of(String s) {
            String lower = s.toLowerCase(Locale.ROOT);
            for (Sub sub : values()) {
                if (sub.name.equals(lower)) {
                    return sub;
                }
            }
            return null;
        }
    }

    private static final String OTHERS = "mcpackhub.resend.others";

    private final MCPackHub plugin;

    public PackHubCommand(MCPackHub plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                             @NotNull String[] args) {
        Sub sub = args.length == 0 ? Sub.HELP : Sub.of(args[0]);
        if (sub == null) {
            plugin.messages().send(sender, "command.unknown", "label", label);
            return true;
        }
        if (!sender.hasPermission(sub.permission)) {
            plugin.messages().send(sender, "command.no-permission");
            return true;
        }
        switch (sub) {
            case HELP -> help(sender, label);
            case STATUS -> status(sender);
            case MERGE -> {
                plugin.hub().mergeNow();
                plugin.messages().send(sender, "merge.started");
            }
            case RESEND -> resend(sender, args, label);
            case RELOAD -> {
                plugin.loadFiles();
                plugin.hub().reload();
                plugin.messages().send(sender, "reload.done");
            }
            case VERSION -> plugin.updateNotifier().showTo(sender);
        }
        return true;
    }

    private void help(CommandSender sender, String label) {
        plugin.messages().raw(sender, "help.header", "version", plugin.getPluginMeta().getVersion());
        for (Sub sub : Sub.values()) {
            if (sender.hasPermission(sub.permission)) {
                plugin.messages().raw(sender, "help.line", "label", label, "sub", sub.name,
                        "desc", plugin.messages().get("help." + sub.name));
            }
        }
    }

    private void status(CommandSender sender) {
        PackHub hub = plugin.hub();
        var m = plugin.messages();
        m.raw(sender, "status.header");
        String state;
        if (!hub.ready()) {
            Set<String> missing = hub.missing();
            state = m.get("status.state-waiting", "plugins", missing.isEmpty() ? "-" : String.join(", ", missing));
        } else if (hub.merging()) {
            state = m.get("status.state-merging");
        } else if (hub.pendingSeconds() >= 0) {
            state = m.get("status.state-pending", "seconds", hub.pendingSeconds());
        } else {
            state = m.get("status.state-idle");
        }
        m.raw(sender, "status.state", "state", state);
        m.raw(sender, "status.host", "host", m.get(hub.usingHttpHub() ? "status.host-httphub" : "status.host-self"),
                "running", m.get(hub.hostRunning() ? "status.answer-yes" : "status.answer-no"));
        m.raw(sender, "status.geyser", "geyser", m.get(hub.geyserConnected() ? "status.answer-yes" : "status.answer-no"));
        m.raw(sender, "status.required", "required",
                m.get(Bukkit.getServer().isResourcePackRequired() ? "status.answer-yes" : "status.answer-no"));

        PackHub.Published j = hub.java();
        m.raw(sender, "status.java", "pack", j == null ? m.get("status.none") : m.get("status.pack-line",
                "sources", j.sources(), "files", j.files(), "size", PackHub.size(j.zip().length),
                "hash", j.sha1Hex().substring(0, 12)));
        m.raw(sender, "status.bedrock", "pack", hub.bedrockHex() == null ? m.get("status.none") : m.get("status.pack-short",
                "sources", hub.bedrockSources(), "files", hub.bedrockFiles(), "hash", hub.bedrockHex().substring(0, 12)));
        if (hub.lastConflicts() > 0) {
            m.raw(sender, "status.conflicts", "count", hub.lastConflicts());
        }

        Map<String, long[]> subs = hub.submissionSummary();
        m.raw(sender, "status.plugins", "count", subs.size());
        for (Map.Entry<String, long[]> e : subs.entrySet()) {
            long[] v = e.getValue();
            m.raw(sender, "status.plugin-line", "plugin", e.getKey(),
                    "java", v[0] < 0 ? "-" : PackHub.size(v[0]),
                    "bedrock", v[1] < 0 ? "-" : PackHub.size(v[1]),
                    "merged", m.get(v[2] == 1 ? "status.merged" : "status.not-merged"));
        }
        List<String> mj = hub.manualNames(false);
        List<String> mb = hub.manualNames(true);
        m.raw(sender, "status.manual", "java", mj.isEmpty() ? "-" : String.join(", ", mj),
                "bedrock", mb.isEmpty() ? "-" : String.join(", ", mb));
        if (sender instanceof Player p) {
            m.raw(sender, "status.self", "status", m.get("player-status." + plugin.hub().players().status(p).name().toLowerCase(Locale.ROOT)));
        }
    }

    private void resend(CommandSender sender, String[] args, String label) {
        if (args.length < 2) {
            if (!(sender instanceof Player p)) {
                plugin.messages().send(sender, "command.usage-resend", "label", label);
                return;
            }
            long wait = plugin.hub().players().selfResendCooldown(p);
            if (wait > 0) {
                plugin.messages().send(sender, "resend.cooldown", "seconds", wait);
                return;
            }
            report(sender, p, plugin.hub().players().send(p));
            return;
        }
        if (!sender.hasPermission(OTHERS)) {
            plugin.messages().send(sender, "command.no-permission");
            return;
        }
        if (args[1].equalsIgnoreCase("all")) {
            int n = 0;
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (plugin.hub().players().send(p) == PlayerPacks.SendResult.SENT) {
                    n++;
                }
            }
            plugin.messages().send(sender, "resend.all", "count", n);
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            plugin.messages().send(sender, "command.player-not-found", "player", args[1]);
            return;
        }
        report(sender, target, plugin.hub().players().send(target));
    }

    private void report(CommandSender sender, Player target, PlayerPacks.SendResult r) {
        String key = switch (r) {
            case SENT -> "resend.sent";
            case NOT_READY -> "resend.not-ready";
            case BEDROCK -> "resend.bedrock";
            case NO_URL -> "resend.no-url";
        };
        plugin.messages().send(sender, key, "player", target.getName());
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias,
                                      @NotNull String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            for (Sub sub : Sub.values()) {
                if (sub.name.startsWith(prefix) && sender.hasPermission(sub.permission)) {
                    out.add(sub.name);
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("resend") && sender.hasPermission(OTHERS)) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if ("all".startsWith(prefix)) {
                out.add("all");
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(p.getName());
                }
            }
        }
        return out;
    }
}
