package clre20.mCPackHub.merge;

import java.util.List;

/**
 * 合併結果。
 *
 * @param bytes     合併後的 zip
 * @param sha1      zip 的 SHA-1
 * @param files     檔案數
 * @param conflicts 不同內容的同名檔案（保留優先順序較高的那份）
 */
public record Merged(byte[] bytes, byte[] sha1, int files, List<Conflict> conflicts) {

    /** 同一個路徑有不同內容：winner 的被保留，loser 的被捨棄。 */
    public record Conflict(String path, String winner, String loser) {
    }

    public String sha1Hex() {
        return ZipFiles.hex(sha1);
    }
}
