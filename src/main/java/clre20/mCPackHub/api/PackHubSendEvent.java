package clre20.mCPackHub.api;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * MCPackHub 送出合併包給一位 Java 版玩家時觸發（主執行緒）。
 * 需要等材質包載入完才能做事的插件（例如播放自訂聲音）可以在這裡把玩家標成「尚未載入」，
 * 再用 PlayerResourcePackStatusEvent 與 {@link PackHubService#javaPackId()} 判斷載入完成。
 */
public final class PackHubSendEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    public PackHubSendEvent(@NotNull Player player) {
        super(player);
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
