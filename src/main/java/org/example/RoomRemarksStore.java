package org.example;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ★備考共有: 部屋の備考（部屋番号 → 備考テキスト）をメイン画面と調整画面で共有する保管場所。
 *
 * メイン画面の「備考設定」と調整画面の「備考設定」は同じマップを読み書きするため、
 * どちらで入力・変更・削除しても、もう一方にそのまま反映される。
 * 調整画面を閉じて開き直しても備考は残る（部屋データファイルを変更した時にリセットする）。
 *
 * すべてSwingのイベントスレッドから呼ばれる前提のため、同期は行わない。
 */
public final class RoomRemarksStore {

    /** 備考本体（部屋番号 → 備考テキスト）。空文字は保持しない。 */
    private static final Map<String, String> REMARKS = new HashMap<>();

    /** レイトアウト設定から自動登録した備考（部屋番号 → 自動登録した文言） */
    private static final Map<String, String> LATE_OUT_AUTO = new HashMap<>();

    private RoomRemarksStore() {
    }

    /**
     * 共有している備考マップそのものを返す（コピーではない）。
     */
    public static Map<String, String> remarks() {
        return REMARKS;
    }

    /**
     * 備考を設定する。空（null・空白のみ）の場合は削除する。
     */
    public static void set(String roomNumber, String remark) {
        String text = remark != null ? remark.trim() : "";
        if (text.isEmpty()) {
            REMARKS.remove(roomNumber);
        } else {
            REMARKS.put(roomNumber, text);
        }
    }

    public static int count() {
        return REMARKS.size();
    }

    /**
     * 備考をすべて消す（部屋データファイルを変更した時）。
     */
    public static void clear() {
        REMARKS.clear();
        LATE_OUT_AUTO.clear();
    }

    /**
     * レイトアウト設定（部屋番号 → アウト予定時刻）を備考「〇〇以降清掃」として反映する。
     *
     * 何度呼んでも、ユーザーが手で直した備考は上書きしない:
     *   ・新しくレイトアウトにした部屋 → 備考が空なら自動登録する
     *   ・時刻を変えた部屋 → 備考が自動登録のままなら新しい時刻に更新する
     *   ・レイトアウトを解除した部屋 → 備考が自動登録のままなら削除する
     *   ・自動登録した備考をユーザーが削除・書き換えした部屋 → そのままにする（復活させない）
     */
    public static void syncLateOut(Map<String, String> lateOutRooms) {
        Map<String, String> wanted = new LinkedHashMap<>();
        if (lateOutRooms != null) {
            lateOutRooms.forEach((room, time) -> wanted.put(room, time + "以降清掃"));
        }

        // 解除されたレイトアウト: 自動登録のままの備考だけ削除
        LATE_OUT_AUTO.entrySet().removeIf(entry -> {
            if (wanted.containsKey(entry.getKey())) {
                return false;
            }
            REMARKS.remove(entry.getKey(), entry.getValue());
            return true;
        });

        for (Map.Entry<String, String> entry : wanted.entrySet()) {
            String room = entry.getKey();
            String text = entry.getValue();
            String previousAuto = LATE_OUT_AUTO.get(room);
            if (text.equals(previousAuto)) {
                continue;  // 反映済み（ユーザーが削除していても復活させない）
            }
            String current = REMARKS.get(room);
            if (current == null ? previousAuto == null : current.equals(previousAuto)) {
                REMARKS.put(room, text);
            }
            LATE_OUT_AUTO.put(room, text);
        }
    }

    /**
     * メイン画面のレイトアウト設定（SystemProperty "lateOutRooms"、形式: 部屋番号=時刻;…）を備考へ反映する。
     */
    public static void syncLateOutFromProperty() {
        Map<String, String> lateOutRooms = new LinkedHashMap<>();
        String saved = System.getProperty("lateOutRooms");
        if (saved != null && !saved.trim().isEmpty()) {
            for (String entry : saved.split(";")) {
                int sep = entry.indexOf('=');
                if (sep <= 0) continue;
                String room = entry.substring(0, sep).trim();
                String time = entry.substring(sep + 1).trim();
                if (!room.isEmpty() && !time.isEmpty()) {
                    lateOutRooms.put(room, time);
                }
            }
        }
        syncLateOut(lateOutRooms);
    }
}
