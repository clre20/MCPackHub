package clre20.mCPackHub.pack;

import clre20.httpHub.api.HttpHubService;
import clre20.httpHub.api.Route;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** 透過 HttpHub 提供合併包：/mcpackhub/pack.zip。只有在 HttpHub 啟用時才會載入這個類別。 */
final class HttpHubHost implements PackHost {

    private static final String PATH = "pack.zip";

    private final Plugin plugin;
    private final HttpHubService hub;
    private volatile Route route;
    private volatile byte[] current;

    private HttpHubHost(Plugin plugin, HttpHubService hub) {
        this.plugin = plugin;
        this.hub = hub;
    }

    /** HttpHub 沒有提供服務時回傳 null。 */
    static PackHost create(Plugin plugin) {
        HttpHubService hub = HttpHubService.get();
        return hub == null ? null : new HttpHubHost(plugin, hub);
    }

    @Override
    public synchronized void publish(byte[] zip) {
        current = zip;
        Route r = route;
        if (zip == null) {
            route = null;
            if (r != null) {
                r.remove();
            }
            return;
        }
        if (r != null && r.active()) {
            r.update(zip, "application/zip");
        } else {
            route = hub.serve(plugin, PATH, zip, "application/zip");
        }
    }

    @Override
    public String url(Player player) {
        Route r = route;
        if (r == null || !r.active()) {
            byte[] zip = current;
            if (zip == null) {
                return null;
            }
            // HttpHub 重新啟用過，路徑已被清掉：重新註冊
            publish(zip);
            r = route;
        }
        return r == null ? null : hub.url(player, r);
    }

    @Override
    public boolean running() {
        return hub.running();
    }

    @Override
    public synchronized void close() {
        Route r = route;
        route = null;
        current = null;
        if (r != null && r.active()) {
            r.remove();
        }
    }
}
