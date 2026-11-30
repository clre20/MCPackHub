package clre20.mCPackHub.api;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

/**
 * MCPackHub 提供給其他插件的服務：把各插件的材質包合併成一份再發給玩家。
 *
 * <pre>{@code
 * PackHubService hub = PackHubService.get();     // 沒裝 MCPackHub 時是 null
 * hub.expect(this);                              // onEnable 時宣告：開機打包前要等我
 * hub.submit(this, javaZip, bedrockMcpack);      // 打包好後提交（沒有的版本給 null）
 * }</pre>
 *
 * <ul>
 *   <li>Java 版與基岩版分開提交，MCPackHub 不做任何轉換。</li>
 *   <li>開機時會等所有 {@link #expect} 過的插件都提交後才合併；之後的變動會集中一段時間再合併一次。</li>
 *   <li>插件停用時，它提交的材質包會自動移除。</li>
 *   <li>提交後由 MCPackHub 發送合併包，提交的插件不要再自己發送。</li>
 *   <li>{@link #expect}、{@link #submit}、{@link #withdraw} 可以在任何執行緒呼叫；其他方法請在主執行緒呼叫。</li>
 * </ul>
 */
public interface PackHubService {

    /** 取得服務；MCPackHub 沒有安裝或沒有啟用時回傳 null。呼叫前請先確認 MCPackHub 已啟用（softdepend）。 */
    static PackHubService get() {
        return Bukkit.getServicesManager().load(PackHubService.class);
    }

    /** 宣告這個插件會提交材質包：開機時合併前會等它（最多等 config 的 startup.max-wait-seconds）。 */
    void expect(Plugin owner);

    /**
     * 提交或取代這個插件的材質包。
     *
     * @param java    Java 版材質包 zip（含 pack.mcmeta），沒有時給 null
     * @param bedrock 基岩版 .mcpack（含 manifest.json），沒有時給 null
     */
    void submit(Plugin owner, byte[] java, byte[] bedrock);

    /** 移除這個插件提交的材質包（也會解除 {@link #expect} 的等待）。 */
    void withdraw(Plugin owner);

    /** 合併包在玩家端的資源包 ID（給 PlayerResourcePackStatusEvent 比對用）。 */
    UUID javaPackId();

    /** 重新送出合併包給這位玩家（基岩版玩家略過）。 */
    void resend(Player player);

    /** 這位玩家是否已載入目前最新的合併包。 */
    boolean isLoaded(Player player);

    /** 這個插件最後提交的 Java 版內容是否已經在目前發送的合併包裡。 */
    boolean isUpToDate(Plugin owner);
}
