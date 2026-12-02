package org.example;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 未チェックイン部屋の「部屋番号変更（ルームチェンジ）」設定の保持・参照。
 *
 * 未チェックイン（状態1）の部屋を、同じ禁煙/喫煙区分・同じ部屋タイプの未販売（状態0）の部屋へ
 * 付け替える。変更元の部屋は未販売（状態0）、変更先の部屋は未チェックイン（状態1）として扱う。
 *
 * SystemProperty "pendingRoomChanges" に「変更元>変更先,変更元>変更先,...」の形式で保存する。
 * 部屋状態CSVを読む各処理は {@link #effectiveStatus(String, String)} を通して状態を取得すること。
 */
public final class PendingRoomChangeStore {

    public static final String PROPERTY_KEY = "pendingRoomChanges";

    private PendingRoomChangeStore() {}

    /** 変更元 → 変更先 のマップを取得する */
    public static Map<String, String> getChanges() {
        Map<String, String> changes = new LinkedHashMap<>();
        String saved = System.getProperty(PROPERTY_KEY);
        if (saved == null || saved.trim().isEmpty()) return changes;

        for (String entry : saved.split(",")) {
            String[] tokens = entry.split(">");
            if (tokens.length < 2) continue;
            String from = tokens[0].trim();
            String to   = tokens[1].trim();
            if (!from.isEmpty() && !to.isEmpty() && !from.equals(to)) {
                changes.put(from, to);
            }
        }
        return changes;
    }

    /** 変更元 → 変更先 のマップを保存する（空ならクリア） */
    public static void save(Map<String, String> changes) {
        if (changes == null || changes.isEmpty()) {
            clear();
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : changes.entrySet()) {
            if (sb.length() > 0) sb.append(",");
            sb.append(e.getKey()).append(">").append(e.getValue());
        }
        System.setProperty(PROPERTY_KEY, sb.toString());
    }

    public static void clear() {
        System.clearProperty(PROPERTY_KEY);
    }

    /**
     * 部屋番号変更を反映した状態コードを返す。
     * ・変更元の部屋（CSV上は未チェックイン=1）→ 未販売=0
     * ・変更先の部屋（CSV上は未販売=0）→ 未チェックイン=1
     * ・それ以外はCSVの状態のまま
     */
    public static String effectiveStatus(String roomNumber, String csvStatus) {
        String saved = System.getProperty(PROPERTY_KEY);
        if (saved == null || saved.isEmpty()) return csvStatus;

        for (Map.Entry<String, String> e : getChanges().entrySet()) {
            if (e.getKey().equals(roomNumber) && "1".equals(csvStatus)) return "0";
            if (e.getValue().equals(roomNumber) && "0".equals(csvStatus)) return "1";
        }
        return csvStatus;
    }

    /**
     * 部屋タイプコードから禁煙/喫煙の区分を返す。
     *   喫煙: S / D / T / FD
     *   電子タバコ : ZS / ZD / ZT（禁煙・喫煙から独立した区分。電子タバコ同士のみ変更可）
     *   禁煙: 上記以外（NS / ND / NT / NFD / ANS / AND / ANT / ADT / ABF / AKS など）
     */
    public static String smokingClass(String roomTypeCode) {
        String code = roomTypeCode == null ? "" : roomTypeCode.trim().toUpperCase();
        switch (code) {
            case "S": case "D": case "T": case "FD":
                return "喫煙";
            default:
                return code.startsWith("Z") ? "電子タバコ" : "禁煙";
        }
    }
}
