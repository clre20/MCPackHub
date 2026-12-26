package clre20.mCPackHub.pack;

import clre20.mCPackHub.MCPackHub;
import clre20.mCPackHub.api.PackHubSendEvent;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 把 Java 版合併包送給玩家並追蹤載入狀態（全部在主執行緒）。
 * 拒絕下載時依 server.properties 的 require-resource-pack 決定是否踢出。
 * 玩家狀態以 UUID 為鍵，離線時移除。
 */
public final class PlayerPacks implements Listener {

    public enum Status { NONE, PENDING, ACCEPTED, DOWNLOADED, LOADED, DECLINED, FAILED, DISCARDED }

    private static final class State {
        Status status = Status.NONE;
        String hash;
        int retries;
        long resendAt;
    }

    /** 玩家自己重新接收的冷卻時間。 */
    private static final long RESEND_COOLDOWN_MS = 10_000L;

    public enum SendResult { SENT, NOT_READY, BEDROCK, NO_URL }

    private final MCPackHub plugin;
    private final PackHub hub;
    private final Map<UUID, State> states = new HashMap<>();

    PlayerPacks(MCPackHub plugin, PackHub hub) {
        this.plugin = plugin;
        this.hub = hub;
    }

    public SendResult send(Player player) {
        PackHub.Published pack = hub.java();
        if (pack == null) {
            return SendResult.NOT_READY;
        }
        if (hub.isBedrock(player)) {
            return SendResult.BEDROCK;
        }
        String url = hub.url(player);
        URI uri = null;
        if (url != null) {
            try {
                uri = URI.create(url);
            } catch (IllegalArgumentException ignored) {
                uri = null;
            }
        }
        if (uri == null) {
            plugin.getLogger().warning(plugin.messages().console(hub.usingHttpHub() ? "no-url-httphub" : "no-url",
                    "player", player.getName()));
            return SendResult.NO_URL;
        }
        ResourcePackRequest request = ResourcePackRequest.resourcePackRequest()
                .packs(ResourcePackInfo.resourcePackInfo(PackHub.JAVA_PACK_ID, uri, pack.sha1Hex()))
                .required(Bukkit.getServer().isResourcePackRequired())
                .prompt(plugin.messages().component("pack.prompt"))
                .replace(false)
                .build();
        State state = states.computeIfAbsent(player.getUniqueId(), k -> new State());
        state.status = Status.PENDING;
        state.hash = pack.sha1Hex();
        Bukkit.getPluginManager().callEvent(new PackHubSendEvent(player));
        player.sendResourcePacks(request);
        return SendResult.SENT;
    }

    /** 玩家自己要求重新接收：冷卻中時回傳剩餘秒數，否則送出並回傳 0。 */
    public long selfResendCooldown(Player player) {
        State state = states.computeIfAbsent(player.getUniqueId(), k -> new State());
        long now = System.currentTimeMillis();
        if (now < state.resendAt) {
            return (state.resendAt - now + 999) / 1000;
        }
        state.resendAt = now + RESEND_COOLDOWN_MS;
        state.retries = 0;
        return 0;
    }

    /** 合併包更新後分批重新發送給線上玩家（拒絕過的不送）。 */
    void pushAll() {
        List<UUID> ids = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            State s = states.get(p.getUniqueId());
            if (s == null || s.status != Status.DECLINED) {
                ids.add(p.getUniqueId());
            }
        }
        int batch = plugin.config().resendBatch();
        long interval = plugin.config().resendIntervalTicks();
        for (int i = 0; i < ids.size(); i++) {
            UUID id = ids.get(i);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Player p = Bukkit.getPlayer(id);
                PackHub.Published pack = hub.java();
                State s = states.get(id);
                if (p != null && pack != null && (s == null || !pack.sha1Hex().equals(s.hash))) {
                    if (s != null) {
                        s.retries = 0;
                    }
                    send(p);
                }
            }, (i / batch) * interval);
        }
    }

    /** 已經沒有任何合併包：從玩家端移除。 */
    void removeFromAll() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (states.remove(p.getUniqueId()) != null) {
                p.removeResourcePacks(PackHub.JAVA_PACK_ID);
            }
        }
    }

    public boolean isLoaded(Player player) {
        State s = states.get(player.getUniqueId());
        PackHub.Published pack = hub.java();
        return s != null && pack != null && s.status == Status.LOADED && pack.sha1Hex().equals(s.hash);
    }

    public Status status(Player player) {
        State s = states.get(player.getUniqueId());
        return s == null ? Status.NONE : s.status;
    }

    void clear() {
        states.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (hub.java() == null) {
            return;
        }
        UUID id = event.getPlayer().getUniqueId();
        Runnable task = () -> {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                send(p);
            }
        };
        long delay = plugin.config().joinDelayTicks();
        if (delay <= 0) {
            task.run();
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, task, delay);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStatus(PlayerResourcePackStatusEvent event) {
        if (!PackHub.JAVA_PACK_ID.equals(event.getID())) {
            return;
        }
        Player player = event.getPlayer();
        State state = states.computeIfAbsent(player.getUniqueId(), k -> new State());
        switch (event.getStatus()) {
            case ACCEPTED -> state.status = Status.ACCEPTED;
            case DOWNLOADED -> state.status = Status.DOWNLOADED;
            case SUCCESSFULLY_LOADED -> {
                state.status = Status.LOADED;
                state.retries = 0;
            }
            case DISCARDED -> state.status = Status.DISCARDED;
            case DECLINED -> {
                state.status = Status.DECLINED;
                // Geyser 替基岩版玩家自動拒絕 Java 材質包；基岩版材質包另外送，不提示也不踢
                // 其他玩家依伺服器設定：server.properties 的 require-resource-pack
                if (hub.isBedrock(player)) {
                    plugin.getLogger().fine("Bedrock player declined Java pack: " + player.getName());
                } else if (Bukkit.getServer().isResourcePackRequired()) {
                    player.kick(plugin.messages().component("pack.kick"));
                } else {
                    plugin.messages().send(player, "pack.declined");
                }
            }
            default -> {
                state.status = Status.FAILED;
                retry(player, state, event.getStatus());
            }
        }
    }

    /** 下載或載入失敗時稍後重送（5、10、15 秒後…），超過次數就放棄。 */
    private void retry(Player player, State state, PlayerResourcePackStatusEvent.Status status) {
        int max = plugin.config().maxRetries();
        state.retries++;
        if (state.retries > max) {
            plugin.getLogger().warning(plugin.messages().console("pack-gave-up", "player", player.getName(),
                    "status", status.name(), "url", String.valueOf(hub.url(player))));
            plugin.messages().send(player, "pack.failed");
            return;
        }
        plugin.getLogger().info(plugin.messages().console("pack-retry", "player", player.getName(),
                "status", status.name(), "count", state.retries, "max", max));
        UUID id = player.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                send(p);
            }
        }, 100L * state.retries);
    }
}
