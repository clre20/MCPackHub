package clre20.mCPackHub.merge;

import java.util.Map;

/**
 * 一份要合併的來源包。
 *
 * @param name  顯示名稱（插件名稱，或 manual:相對路徑）
 * @param files 已解開的檔案（路徑已正規化）
 */
public record Source(String name, Map<String, byte[]> files) {
}
