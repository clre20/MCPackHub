package clre20.mCPackHub.pack;

import org.bukkit.entity.Player;

/** 合併包的下載來源（HttpHub 或內建的 HTTP 伺服器）。用介面隔開，沒裝 HttpHub 時不會載入它的類別。 */
interface PackHost {

    /** 換成新的內容（網址不變）；null 代表目前沒有合併包。 */
    void publish(byte[] zip);

    /** 這位玩家的下載網址（不含 ?v=）；取不到位址時回傳 null。 */
    String url(Player player);

    /** HTTP 伺服器是否在運作。 */
    boolean running();

    /** 移除註冊的路徑或關閉伺服器。 */
    void close();
}
