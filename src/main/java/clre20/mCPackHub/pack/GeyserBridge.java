package clre20.mCPackHub.pack;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Geyser 整合：基岩版玩家登入時送出合併後的 .mcpack。只有伺服器有裝 Geyser 時才會載入這個類別。
 * 基岩版用戶端只在登入時下載材質包，所以新的合併包要等玩家重新登入才會套用。
 */
final class GeyserBridge {

    private final EventRegistrar registrar;
    private final BiConsumer<String, String> onError;
    private volatile ResourcePack pack;

    GeyserBridge(Object plugin, BiConsumer<String, String> onError) {
        this.registrar = EventRegistrar.of(plugin);
        this.onError = onError;
        GeyserApi.api().eventBus().subscribe(registrar, SessionLoadResourcePacksEvent.class, this::onLoadPacks);
    }

    private void onLoadPacks(SessionLoadResourcePacksEvent event) {
        ResourcePack p = pack;
        if (p == null) {
            return;
        }
        try {
            event.register(p, new ResourcePackOption<?>[0]);
        } catch (Exception e) {
            onError.accept("bedrock-send-failed", String.valueOf(e.getMessage()));
        }
    }

    /** 換成新的合併包；null 代表不送。 */
    void setPack(Path path) {
        if (path == null) {
            pack = null;
            return;
        }
        try {
            pack = ResourcePack.create(PackCodec.path(path));
        } catch (Exception e) {
            pack = null;
            onError.accept("bedrock-load-failed", String.valueOf(e.getMessage()));
        }
    }

    boolean isBedrock(UUID uuid) {
        try {
            return GeyserApi.api().connectionByUuid(uuid) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    void close() {
        try {
            GeyserApi.api().eventBus().unregisterAll(registrar);
        } catch (Throwable ignored) {
            // Geyser 已先停用
        }
        pack = null;
    }
}
