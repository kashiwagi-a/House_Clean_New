package org.example;

import javax.swing.*;
import javax.swing.table.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;
import java.time.format.DateTimeFormatter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.util.OptionalInt;

/**
 * 清掃割り当て編集GUI
 * スタッフ入れ替え機能・残し部屋設定機能追加版
 * ★修正: エコ清掃部屋のポイント計算問題を修正
 * ★修正: 表示順序変更と列変更（ポイント→内ツイン数、調整後スコア→内エコ部屋数、総部屋数追加）
 * ★追加: 複数解切り替え機能
 */
public class AssignmentEditorGUI extends JFrame {

    // 既存のフィールド
    private JTable assignmentTable;
    private DefaultTableModel tableModel;
    private JLabel statusLabel;
    protected Map<String, StaffData> staffDataMap;
    protected RoomAssignmentApplication.ProcessingResult processingResult;
    protected List<AdaptiveRoomOptimizer.StaffAssignment> currentAssignments;
    private JPanel summaryPanel;

    // 部屋番号管理
    protected Map<String, List<FileProcessor.Room>> detailedRoomAssignments;
    protected RoomNumberAssigner roomAssigner;

    // ★追加: 残し部屋管理
    private Set<String> excludedRooms = new HashSet<>();

    // ★新規: 未割り当て発の残し部屋管理（既存の残し部屋設定とは別管理。設定・解除は未割り当てダイアログ内で行う）
    private Set<String> unassignedExcludedRooms = new HashSet<>();

    // ★新規: 備考設定（部屋番号 → 備考テキスト）
    // ★備考共有: メイン画面の「備考設定」と同じマップを共有する（どちらで編集しても双方に反映される）
    private final Map<String, String> roomRemarksMap = RoomRemarksStore.remarks();

    // ★エコ変更: 通常清掃からエコ清掃へ変更中の部屋（部屋番号 → 変更内容）。全解共通。
    private final Map<String, EcoChange> ecoChanges = new LinkedHashMap<>();

    // ★エコ変更: 一度でもエコ変更した部屋の「変更前／エコ」の部屋オブジェクト（部屋番号 → {変更前, エコ}）。
    //   取り消し後も保持し、過去の状態で計算された解の部屋番号割り当てに使う。
    private final Map<String, FileProcessor.Room[]> ecoRoomPairs = new HashMap<>();

    // ★エコ変更: 現在の解一式を計算した時点でエコ変更されていた部屋
    //   （初回は空。再最適化・手動割り当て反映時にその時点の変更内容で更新する）
    private Set<String> ecoChangedAtOptimization = new HashSet<>();

    /**
     * ★エコ変更: 1部屋分のエコ変更内容（取り消し時に元へ戻すための情報を含む）
     */
    private static class EcoChange {
        final String staffName;        // 変更時の担当スタッフ（部屋割り振り設定の室数を減らした相手）
        String distributionField;      // 減らした室数の区分（mainSingle/mainTwin/annexSingle/annexTwin、null=未調整）
        boolean ecoLimitRaised;        // ECO上限を+1したか
        boolean dbWritten;             // データベースへ書き戻したか
        String dbPreviousStatus;       // 書き戻し前の状態（null=レコード無し）

        EcoChange(String staffName) {
            this.staffName = staffName;
        }
    }

    // ★スタッフ名変更: 元の名前 -> 表示名。
    //   部屋割り振り設定・再最適化・解の切り替えは元の名前をキーにしているため、
    //   内部の名前は変えずに、画面表示とExcel出力だけを表示名に差し替える。
    private final Map<String, String> staffDisplayNames = new HashMap<>();

    /** ★スタッフ名変更: 画面表示・出力用の名前を返す（変更していなければ元の名前） */
    private String displayName(String staffName) {
        if (staffName == null) return null;
        return staffDisplayNames.getOrDefault(staffName, staffName);
    }

    /** ★スタッフ名変更: スタッフ選択プルダウンを表示名で描画する（選択値は元の名前のまま） */
    private void applyStaffNameRenderer(JComboBox<String> combo) {
        combo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value,
                                                          int index, boolean isSelected, boolean cellHasFocus) {
                return super.getListCellRendererComponent(list,
                        value instanceof String ? displayName((String) value) : value,
                        index, isSelected, cellHasFocus);
            }
        });
    }

    /** ★スタッフ名変更: 選択中スタッフの表示名を変更するダイアログ */
    private void showStaffRenameDialog(String staffName) {
        if (staffName == null || !staffDataMap.containsKey(staffName)) return;
        String current = displayName(staffName);
        Object input = JOptionPane.showInputDialog(this,
                "新しいスタッフ名を入力してください\n（空欄にすると元の名前「" + staffName + "」に戻ります）",
                "スタッフ名変更", JOptionPane.PLAIN_MESSAGE, null, null, current);
        if (input == null) return;  // キャンセル
        String newName = input.toString().trim();
        if (newName.isEmpty()) newName = staffName;
        if (newName.equals(current)) return;

        // 他のスタッフと同じ名前は不可（出力時に区別できなくなるため）
        for (String other : staffDataMap.keySet()) {
            if (other.equals(staffName)) continue;
            if (newName.equals(other) || newName.equals(displayName(other))) {
                JOptionPane.showMessageDialog(this,
                        "「" + newName + "」は他のスタッフが使用しています", "エラー",
                        JOptionPane.WARNING_MESSAGE);
                return;
            }
        }

        if (newName.equals(staffName)) {
            staffDisplayNames.remove(staffName);
        } else {
            staffDisplayNames.put(staffName, newName);
        }
        refreshTable();
        statusLabel.setText(String.format("スタッフ名を「%s」から「%s」に変更しました", current, newName));
    }

    // ★追加: グループ境界の行インデックス（罫線表示用）
    private Set<Integer> groupBoundaryRows = new HashSet<>();

    // ★追加: 複数解切り替え用フィールド
    private int currentSolutionIndex = 0;
    private JButton prevSolutionButton;
    private JButton nextSolutionButton;
    private JLabel solutionIndexLabel;
    private JPanel solutionNavigationPanel;

    // ★★解ごと編集保持: 解インデックス → 編集状態スナップショット
    // 解切り替え時に現在の編集状態（部屋移動・部屋交換・スタッフ入れ替え・残し部屋等）を
    // 自動保存し、その解に戻った際に復元する。残し部屋も解ごとに保持する。
    // 再最適化・手動割り当て反映時は解一式が入れ替わるため全クリアする。
    private final Map<Integer, SolutionEditState> solutionEditStates = new HashMap<>();

    /**
     * ★★解ごと編集保持: 1つの解の編集状態スナップショット
     * コンテナ（リスト・マップ・セット）はコピーして保持する。
     * 中身のオブジェクト（StaffData・Room等）は参照共有だが、解切り替え時の
     * 従来の再構築処理は毎回新しいStaffData・部屋リストを生成するため、
     * 他の解の操作によってスナップショットの中身が書き換わることはない。
     */
    private static class SolutionEditState {
        final List<AdaptiveRoomOptimizer.StaffAssignment> assignments;
        final Map<String, StaffData> staffData;
        final Map<String, List<FileProcessor.Room>> detailedRooms;
        final Set<String> excluded;
        final Set<String> unassignedExcluded;

        SolutionEditState(List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
                          Map<String, StaffData> staffData,
                          Map<String, List<FileProcessor.Room>> detailedRooms,
                          Set<String> excluded,
                          Set<String> unassignedExcluded) {
            this.assignments = new ArrayList<>(assignments);
            this.staffData = new HashMap<>(staffData);
            this.detailedRooms = new HashMap<>(detailedRooms);
            this.excluded = new HashSet<>(excluded);
            this.unassignedExcluded = new HashSet<>(unassignedExcluded);
        }
    }

    // ★修正: 部屋タイプ別のポイント（ECOは削除）
    private static final Map<String, Double> ROOM_POINTS = new HashMap<>() {{
        put("S", 1.0);
        put("D", 1.0);
        put("T", 1.67);
        put("FD", 2.0);
        // put("ECO", 0.2); ← 削除（エコ清掃は部屋タイプではない）
    }};

    /**
     * スタッフデータ拡張版
     * ★修正: ツイン数、エコ部屋数、換算値、制約タイプを追加
     */
    static class StaffData {
        String id;
        String name;
        String originalName;  // ★追加: ソート位置安定化用（初期値で固定、入れ替え時も不変）
        List<Integer> floors;
        Map<Integer, AdaptiveRoomOptimizer.RoomAllocation> roomsByFloor;
        Map<Integer, List<FileProcessor.Room>> detailedRoomsByFloor;
        Map<Integer, List<FileProcessor.Room>> originalDetailedRoomsByFloor;  // ★追加: 元の部屋データ保持用
        int totalRooms;
        double totalPoints;
        double adjustedScore;
        boolean hasMainBuilding;
        boolean hasAnnexBuilding;
        AdaptiveRoomOptimizer.BathCleaningType bathCleaningType;

        // ★追加: 新しいフィールド
        int twinRoomCount;           // 内ツイン数
        int ecoRoomCount;            // 内エコ部屋数
        int normalSingleRoomCount;   // 通常シングル数（エコでもツインでもない部屋）
        double convertedTotalRooms;  // 総部屋数（換算値）
        String constraintType;       // 制約タイプ
        boolean isLinenClosetCleaning;      // ★★追加: リネン庫清掃担当
        List<Integer> linenClosetFloors;    // ★★追加: リネン庫担当フロア（具体的なフロア番号）
        boolean isSuppliesOrder;            // ★追加: 備品発注担当（通常清掃から-6室）

        StaffData(AdaptiveRoomOptimizer.StaffAssignment assignment,
                  AdaptiveRoomOptimizer.BathCleaningType bathType,
                  String constraintType) {
            this.id = assignment.staff.id;
            this.name = assignment.staff.name;
            this.originalName = assignment.staff.name;  // ★追加: ソート位置安定化用に初期名を保持
            this.floors = new ArrayList<>(assignment.floors);
            this.roomsByFloor = new HashMap<>(assignment.roomsByFloor);
            this.detailedRoomsByFloor = new HashMap<>();
            this.originalDetailedRoomsByFloor = new HashMap<>();  // ★追加
            this.bathCleaningType = bathType;
            this.constraintType = constraintType != null ? constraintType : "制限なし";
            this.isLinenClosetCleaning = assignment.isLinenClosetCleaning;
            this.linenClosetFloors = assignment.getLinenClosetFloors();
            this.isSuppliesOrder = assignment.isSuppliesOrder;
            this.hasMainBuilding = assignment.floors.stream().anyMatch(f -> f <= 10);
            this.hasAnnexBuilding = assignment.floors.stream().anyMatch(f -> f > 10);

            calculatePoints();
        }

        /**
         * ★修正: ポイント計算メソッド（エコ清掃問題を修正）
         */
        private void calculatePoints() {
            double totalPoints = 0;
            int totalRooms = 0;

            for (AdaptiveRoomOptimizer.RoomAllocation allocation : roomsByFloor.values()) {
                for (Map.Entry<String, Integer> entry : allocation.roomCounts.entrySet()) {
                    String type = entry.getKey();
                    int count = entry.getValue();
                    totalPoints += ROOM_POINTS.getOrDefault(type, 1.0) * count;
                    totalRooms += count;
                }
                // ★修正: エコ部屋は別途処理しない（本来の部屋タイプでカウント済み）
                totalRooms += allocation.ecoRooms;  // 部屋数にだけ加算
            }

            // 大浴場清掃のポイント調整
            if (bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                totalPoints += bathCleaningType.reduction;
            } else if (isSuppliesOrder) {
                // ★追加: 備品発注担当のポイント調整（-6室分を補正）
                totalPoints += AdaptiveRoomOptimizer.SUPPLIES_ORDER_REDUCTION;
            }

            this.totalPoints = totalPoints;
            this.totalRooms = totalRooms;
            this.adjustedScore = totalPoints;

            // ★追加: 新しい値を計算
            calculateExtendedMetrics();
        }

        /**
         * ★追加: 拡張メトリクスを計算（ツイン数、エコ部屋数、換算値）
         * ★修正: ツイン数はエコ部屋を含めない
         * ★修正: 通常シングル数を追加（エコでもツインでもない部屋）
         */
        private void calculateExtendedMetrics() {
            this.twinRoomCount = 0;
            this.ecoRoomCount = 0;
            this.normalSingleRoomCount = 0;

            // ★修正: detailedRoomsByFloorから集計（ツイン数とエコ部屋数の両方）
            for (Map.Entry<Integer, List<FileProcessor.Room>> entry : detailedRoomsByFloor.entrySet()) {
                for (FileProcessor.Room room : entry.getValue()) {
                    if (room.isEco) {
                        // エコ部屋はエコ数にのみカウント
                        this.ecoRoomCount++;
                    } else if (isTwinRoom(room.roomType)) {
                        // エコではないツインのみをツイン数にカウント
                        this.twinRoomCount++;
                    } else {
                        // エコでもツインでもない部屋 = 通常シングル
                        this.normalSingleRoomCount++;
                    }
                }
            }

            // 換算値計算
            this.convertedTotalRooms = calculateConvertedTotal();
        }

        /**
         * ★追加: ツイン部屋判定
         */
        private boolean isTwinRoom(String roomType) {
            return "T".equals(roomType) || "NT".equals(roomType) ||
                    "ANT".equals(roomType) || "ADT".equals(roomType) ||
                    "FD".equals(roomType) || "NFD".equals(roomType);
        }

        /**
         * 換算値合計を計算
         * AdaptiveRoomOptimizer の共通メソッドへ委譲
         */
        private double calculateConvertedTotal() {
            // detailedRoomsByFloorから実際の部屋数を取得
            int actualTotalRooms = 0;
            for (List<FileProcessor.Room> rooms : detailedRoomsByFloor.values()) {
                actualTotalRooms += rooms.size();
            }
            // detailedRoomsByFloorが空の場合はtotalRoomsを使用（フォールバック）
            if (actualTotalRooms == 0) {
                actualTotalRooms = this.totalRooms;
            }

            int normalRooms = actualTotalRooms - this.twinRoomCount - this.ecoRoomCount;
            int linenFloors = (this.linenClosetFloors != null ? this.linenClosetFloors.size() : 0);

            // 共通メソッドへ委譲
            return AdaptiveRoomOptimizer.calculateConvertedScore(
                    normalRooms, this.twinRoomCount, this.ecoRoomCount, linenFloors);
        }

        String getWorkerTypeDisplay() {
            StringBuilder sb = new StringBuilder();

            // 大浴場清掃タイプを表示
            if (bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                sb.append(bathCleaningType.displayName);
            } else if (isSuppliesOrder) {
                // ★追加: 備品発注担当
                sb.append("備品発注");
            } else {
                sb.append("通常");
            }

            // 制約タイプを追加表示（制限なし以外の場合）
            if (constraintType != null && !"制限なし".equals(constraintType)) {
                sb.append("/").append(constraintType);
            }

            return sb.toString();
        }

        String getLinenClosetDisplay() {
            if (!isLinenClosetCleaning || linenClosetFloors == null || linenClosetFloors.isEmpty()) {
                return "";
            }
            List<Integer> sorted = new ArrayList<>(linenClosetFloors);
            Collections.sort(sorted);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < sorted.size(); i++) {
                if (i > 0) sb.append(",");
                int f = sorted.get(i);
                if (f > 20) {
                    sb.append("別").append(f - 20).append("F");
                } else {
                    sb.append(f).append("F");
                }
            }
            return sb.toString();
        }

        String getDetailedRoomDisplay() {
            StringBuilder sb = new StringBuilder();
            List<Integer> sortedFloors = new ArrayList<>(floors);
            Collections.sort(sortedFloors);

            for (int i = 0; i < sortedFloors.size(); i++) {
                if (i > 0) sb.append(" ");

                int floor = sortedFloors.get(i);
                sb.append(getFloorDisplayName(floor)).append("(");

                // 詳細部屋情報がある場合
                if (detailedRoomsByFloor.containsKey(floor)) {
                    List<FileProcessor.Room> rooms = detailedRoomsByFloor.get(floor);
                    List<String> roomNumbers = rooms.stream()
                            .map(room -> room.roomNumber)
                            .sorted()
                            .collect(Collectors.toList());
                    sb.append(String.join(",", roomNumbers));
                } else {
                    // 基本情報のみ
                    AdaptiveRoomOptimizer.RoomAllocation allocation = roomsByFloor.get(floor);
                    if (allocation != null) {
                        List<String> roomInfo = new ArrayList<>();
                        for (Map.Entry<String, Integer> entry : allocation.roomCounts.entrySet()) {
                            roomInfo.add(entry.getKey() + ":" + entry.getValue());
                        }
                        if (allocation.ecoRooms > 0) {
                            roomInfo.add("エコ:" + allocation.ecoRooms);
                        }
                        sb.append(String.join(" ", roomInfo));
                    }
                }
                sb.append(")");
            }

            return sb.toString();
        }

        private String getRoomColor(FileProcessor.Room room) {
            // エコ清掃部屋は青
            if (room.isEco) {
                return "#0000FF";  // 青
            }

            // ツインは黄色（ゴールド系で見やすい色）
            // 本館ツイン: T, NT / 別館ツイン: ANT, ADT
            String type = room.roomType;
            if ("T".equals(type) || "NT".equals(type) || "ANT".equals(type) || "ADT".equals(type)) {
                return "#CC9900";  // 黄色（ゴールド系）
            }

            // シングル等は黒（デフォルト）
            return "#000000";
        }

        String getRoomDisplay() {
            StringBuilder sb = new StringBuilder();
            List<Integer> sortedFloors = new ArrayList<>(floors);
            Collections.sort(sortedFloors);

            for (int i = 0; i < sortedFloors.size(); i++) {
                if (i > 0) sb.append(" ");

                int floor = sortedFloors.get(i);
                sb.append(getFloorDisplayName(floor)).append("(");

                AdaptiveRoomOptimizer.RoomAllocation allocation = roomsByFloor.get(floor);
                if (allocation != null) {
                    List<String> roomInfo = new ArrayList<>();
                    for (Map.Entry<String, Integer> entry : allocation.roomCounts.entrySet()) {
                        roomInfo.add(entry.getKey() + ":" + entry.getValue());
                    }
                    if (allocation.ecoRooms > 0) {
                        roomInfo.add("エコ:" + allocation.ecoRooms);
                    }
                    sb.append(String.join(" ", roomInfo));
                }
                sb.append(")");
            }

            return sb.toString();
        }

        String getColoredDetailedRoomDisplay() {
            StringBuilder sb = new StringBuilder("<html>");
            List<Integer> sortedFloors = new ArrayList<>(floors);
            Collections.sort(sortedFloors);

            for (int i = 0; i < sortedFloors.size(); i++) {
                if (i > 0) sb.append(" ");

                int floor = sortedFloors.get(i);
                sb.append(getFloorDisplayNameShort(floor)).append("（");

                // 詳細部屋情報がある場合は集計形式で表示
                if (detailedRoomsByFloor.containsKey(floor)) {
                    List<FileProcessor.Room> rooms = detailedRoomsByFloor.get(floor);

                    // 集計: シングル（エコではない非ツイン）、ツイン（エコではないツイン）、エコ
                    int singleCount = 0;
                    int twinCount = 0;
                    int ecoCount = 0;

                    for (FileProcessor.Room room : rooms) {
                        if (room.isEco) {
                            ecoCount++;
                        } else if (isTwinRoom(room.roomType)) {
                            twinCount++;
                        } else {
                            singleCount++;
                        }
                    }

                    List<String> summaryParts = new ArrayList<>();
                    if (singleCount > 0) {
                        summaryParts.add("シングル" + singleCount + "部屋");
                    }
                    if (twinCount > 0) {
                        summaryParts.add("<font color='#CC9900'>ツイン" + twinCount + "部屋</font>");
                    }
                    if (ecoCount > 0) {
                        summaryParts.add("<font color='#0000FF'>エコ" + ecoCount + "部屋</font>");
                    }
                    sb.append(String.join("、", summaryParts));
                } else {
                    // 基本情報のみ（色分けなし）
                    AdaptiveRoomOptimizer.RoomAllocation allocation = roomsByFloor.get(floor);
                    if (allocation != null) {
                        List<String> roomInfo = new ArrayList<>();
                        for (Map.Entry<String, Integer> entry : allocation.roomCounts.entrySet()) {
                            roomInfo.add(entry.getKey() + ":" + entry.getValue());
                        }
                        if (allocation.ecoRooms > 0) {
                            roomInfo.add("エコ:" + allocation.ecoRooms);
                        }
                        sb.append(String.join(" ", roomInfo));
                    }
                }
                sb.append("）");
            }

            // ★★追加: リネン庫清掃情報を表示（具体的なフロア番号）
            if (isLinenClosetCleaning && linenClosetFloors != null && !linenClosetFloors.isEmpty()) {
                List<Integer> sorted = new ArrayList<>(linenClosetFloors);
                Collections.sort(sorted);
                StringBuilder floorSb = new StringBuilder();
                for (int i = 0; i < sorted.size(); i++) {
                    if (i > 0) floorSb.append(",");
                    int f = sorted.get(i);
                    if (f > 20) {
                        floorSb.append("別館").append(f - 20).append("F");
                    } else {
                        floorSb.append(f).append("F");
                    }
                }
                sb.append(" <font color='#009900'><b>[リネン庫: ").append(floorSb).append("]</b></font>");
            }

            sb.append("</html>");
            return sb.toString();
        }

        /**
         * 階数を短い形式で表示（2F、別館3F など）
         */
        private String getFloorDisplayNameShort(int floor) {
            if (floor <= 20) {
                return floor + "F";
            } else {
                int annexFloor = floor - 20;
                return "別館" + annexFloor + "F";
            }
        }

        private String getFloorDisplayName(int floor) {
            if (floor <= 20) {
                return floor + "階";
            } else {
                int annexFloor = floor - 20;
                return "別館" + annexFloor + "階";
            }
        }
    }

    /**
     * 部屋リストアイテム
     */
    /** 表示用の部屋タイプ。CSVの詳細コード（NS, ND, ANS など）があればそれを返す。 */
    static String detailedType(FileProcessor.Room room) {
        return (room.rawRoomType != null && !room.rawRoomType.isEmpty()) ? room.rawRoomType : room.roomType;
    }

    static class RoomListItem {
        FileProcessor.Room room;
        int floor;

        RoomListItem(FileProcessor.Room room, int floor) {
            this.room = room;
            this.floor = floor;
        }

        @Override
        public String toString() {
            String floorName = floor <= 20 ?
                    floor + "階" : "別館" + (floor - 20) + "階";
            // エコ部屋の場合は「エコ」を表示
            String typeDisplay = room.isEco ? detailedType(room) + "/エコ" : detailedType(room);
            return room.roomNumber + " (" + typeDisplay + ") - " + floorName;
        }
    }

    /**
     * 部屋リストセルレンダラー
     */
    static class RoomListCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value,
                                                      int index, boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);

            if (value instanceof RoomListItem) {
                RoomListItem item = (RoomListItem) value;
                setText(item.toString());

                // エコ部屋は最優先で青色
                if (item.room.isEco) {
                    setForeground(java.awt.Color.BLUE);
                } else {
                    // 通常部屋は部屋タイプで色分け
                    switch (item.room.roomType) {
                        case "T":
                        case "NT":
                        case "ANT":
                        case "ADT":
                            setForeground(new java.awt.Color(204, 153, 0)); // ゴールド（ツイン）
                            break;
                        case "FD":
                            setForeground(java.awt.Color.RED);
                            break;
                        default:
                            setForeground(java.awt.Color.BLACK); // シングル等
                    }
                }
            }

            return this;
        }
    }

    /**
     * ★追加: グループ境界に罫線を描画するカスタムレンダラー
     */
    class GroupSeparatorCellRenderer extends DefaultTableCellRenderer {
        private final Set<Integer> boundaryRows;
        private final boolean centerAlign;

        public GroupSeparatorCellRenderer(Set<Integer> boundaryRows, boolean centerAlign) {
            this.boundaryRows = boundaryRows;
            this.centerAlign = centerAlign;
            if (centerAlign) {
                setHorizontalAlignment(JLabel.CENTER);
            }
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);

            // グループ境界の行の場合、上部に太い罫線を描画
            if (boundaryRows.contains(row)) {
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(2, 0, 0, 0, new java.awt.Color(100, 100, 100)),
                        BorderFactory.createEmptyBorder(0, 2, 0, 2)
                ));
            } else {
                setBorder(BorderFactory.createEmptyBorder(0, 2, 0, 2));
            }

            return c;
        }
    }

    /**
     * ★追加: 担当階・部屋詳細列用のHTML対応カスタムレンダラー
     */
    class GroupSeparatorHtmlCellRenderer extends DefaultTableCellRenderer {
        private final Set<Integer> boundaryRows;

        public GroupSeparatorHtmlCellRenderer(Set<Integer> boundaryRows) {
            this.boundaryRows = boundaryRows;
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);

            // グループ境界の行の場合、上部に太い罫線を描画
            if (boundaryRows.contains(row)) {
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(2, 0, 0, 0, new java.awt.Color(100, 100, 100)),
                        BorderFactory.createEmptyBorder(0, 2, 0, 2)
                ));
            } else {
                setBorder(BorderFactory.createEmptyBorder(0, 2, 0, 2));
            }

            return c;
        }
    }

    /**
     * コンストラクタ
     * ★修正: bathCleaningAssignments → bathAssignments に変更
     * ★修正: staff.id → staff.name に変更（bathAssignmentsのキーはスタッフ名）
     */
    public AssignmentEditorGUI(RoomAssignmentApplication.ProcessingResult result) {
        this.processingResult = result;

        if (result.optimizationResult != null) {
            this.currentAssignments = new ArrayList<>(result.optimizationResult.assignments);
        } else {
            this.currentAssignments = new ArrayList<>();
        }

        this.staffDataMap = new HashMap<>();
        this.detailedRoomAssignments = new HashMap<>();

        if (result.cleaningDataObj != null) {
            this.roomAssigner = new RoomNumberAssigner(result.cleaningDataObj);
        }

        if (result.optimizationResult != null) {
            for (AdaptiveRoomOptimizer.StaffAssignment assignment : currentAssignments) {
                // ★修正: bathCleaningAssignments → bathAssignments
                // ★修正: staff.id → staff.name（キーがスタッフ名になっている）
                AdaptiveRoomOptimizer.BathCleaningType bathType =
                        result.optimizationResult.config.bathAssignments.getOrDefault(
                                assignment.staff.name,
                                AdaptiveRoomOptimizer.BathCleaningType.NONE);

                // ★追加: 制約タイプを取得
                String constraintType = getConstraintType(assignment.staff.name);

                staffDataMap.put(assignment.staff.name, new StaffData(assignment, bathType, constraintType));
            }
        }

        if (roomAssigner != null) {
            assignRoomNumbers();
        }

        // ★残し部屋(事前設定): メイン画面で除外された部屋を「未割り当て発の残し部屋」として引き継ぐ
        seedPreExcludedRooms();

        // ★レイトアウト: メイン画面で設定されたレイトアウト部屋を備考に引き継ぐ
        seedLateOutRemarks();

        initializeGUI();
        loadAssignmentData();
    }

    /**
     * ★残し部屋(事前設定): メイン画面で除外された部屋を「未割り当て発の残し部屋」に登録する
     * これにより未割り当てダイアログでの解除・手動割り当てと、
     * 出力Excelの「残し部屋」ブロックへの出力（既存ロジック）が可能になる
     */
    private void seedPreExcludedRooms() {
        if (processingResult != null && processingResult.cleaningDataObj != null
                && processingResult.cleaningDataObj.preExcludedRooms != null) {
            for (FileProcessor.Room room : processingResult.cleaningDataObj.preExcludedRooms) {
                unassignedExcludedRooms.add(room.roomNumber);
            }
        }
    }

    /**
     * ★レイトアウト: メイン画面で設定されたレイトアウト部屋の備考を自動登録する
     * ★備考共有: 備考はメイン画面と共有しているため、登録は RoomRemarksStore に任せる。
     * （ユーザーが削除・書き換えた備考は、調整画面を開き直しても復活・上書きされない）
     */
    private void seedLateOutRemarks() {
        RoomRemarksStore.syncLateOutFromProperty();
    }

    /**
     * ★追加: スタッフの制約タイプを取得
     */
    private String getConstraintType(String staffName) {
        if (processingResult.optimizationResult != null &&
                processingResult.optimizationResult.config != null &&
                processingResult.optimizationResult.config.pointConstraints != null) {

            AdaptiveRoomOptimizer.PointConstraint constraint =
                    processingResult.optimizationResult.config.pointConstraints.get(staffName);

            if (constraint != null) {
                return constraint.constraintType;
            }
        }
        return "制限なし";
    }

    /**
     * 静的メソッドとして追加（既存コードとの互換性のため）
     */
    public static void showEditor(RoomAssignmentApplication.ProcessingResult result) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception e) {
                // デフォルトのルック&フィールを使用
            }

            AssignmentEditorGUI editor = new AssignmentEditorGUI(result);
            editor.setVisible(true);
        });
    }

    /**
     * ★修正: GUI初期化（列名変更）
     */
    protected void initializeGUI() {
        setTitle("清掃割り当て調整 - " +
                (processingResult.optimizationResult != null ?
                        processingResult.optimizationResult.targetDate.format(
                                DateTimeFormatter.ofPattern("yyyy年MM月dd日")) : ""));
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());

        JPanel mainPanel = new JPanel(new BorderLayout());

        // ★修正: 列名変更（ポイント→内ツイン数、調整後スコア→内エコ部屋数、総部屋数追加）
        // ★修正: 部屋数→通常シングル数に変更
        String[] columnNames = {
                "スタッフ名", "作業者タイプ", "リネン庫担当階", "通常シングル数", "内ツイン数", "内エコ部屋数", "総部屋数", "担当階・部屋詳細"
        };

        tableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 2; // リネン庫担当階列のみ編集可能
            }

            @Override
            public void setValueAt(Object aValue, int row, int column) {
                super.setValueAt(aValue, row, column);
                if (column == 2) {
                    String staffName = (String) getValueAt(row, 0);
                    StaffData staffData = staffDataMap.get(staffName);
                    if (staffData == null) return;
                    String input = aValue != null ? aValue.toString().trim() : "";
                    List<Integer> parsed = parseLinenClosetInput(input);
                    staffData.linenClosetFloors = parsed;
                    staffData.isLinenClosetCleaning = !parsed.isEmpty();
                    staffData.calculateExtendedMetrics();
                    recalculateStaffPoints(staffData);
                    // 全列を再描画（F抜け防止・総部屋数更新・他列も反映）
                    refreshTable();
                    updateSummaryPanel();
                }
            }
        };

        assignmentTable = new JTable(tableModel);
        assignmentTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // 読みやすさのため表の文字・行の高さを拡大
        java.awt.Font tableFont = assignmentTable.getFont().deriveFont(16f);
        assignmentTable.setFont(tableFont);
        assignmentTable.getTableHeader().setFont(tableFont);
        assignmentTable.setRowHeight(30);

        // ★修正: グループ境界罫線対応のカスタムレンダラーを使用
        // 中央揃えの列用レンダラー
        GroupSeparatorCellRenderer centerRenderer = new GroupSeparatorCellRenderer(groupBoundaryRows, true);
        // 左揃えの列用レンダラー
        GroupSeparatorCellRenderer leftRenderer = new GroupSeparatorCellRenderer(groupBoundaryRows, false);
        // HTML対応の詳細列用レンダラー
        GroupSeparatorHtmlCellRenderer htmlRenderer = new GroupSeparatorHtmlCellRenderer(groupBoundaryRows);

        // ★修正: 列インデックス調整（各列にカスタムレンダラーを適用）
        // ★スタッフ名変更: モデルの値は元の名前のまま、表示だけ表示名にする
        assignmentTable.getColumnModel().getColumn(0).setCellRenderer(
                new GroupSeparatorCellRenderer(groupBoundaryRows, false) {
                    @Override
                    public Component getTableCellRendererComponent(JTable table, Object value,
                                                                   boolean isSelected, boolean hasFocus, int row, int column) {
                        return super.getTableCellRendererComponent(table,
                                value instanceof String ? displayName((String) value) : value,
                                isSelected, hasFocus, row, column);
                    }
                });   // スタッフ名
        // ★スタッフ名変更: スタッフ名セルのダブルクリックで名前変更
        assignmentTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2) return;
                int row = assignmentTable.rowAtPoint(e.getPoint());
                int col = assignmentTable.columnAtPoint(e.getPoint());
                if (row >= 0 && col >= 0 && assignmentTable.convertColumnIndexToModel(col) == 0) {
                    showStaffRenameDialog((String) tableModel.getValueAt(row, 0));
                }
            }
        });
        assignmentTable.getColumnModel().getColumn(1).setCellRenderer(centerRenderer); // 作業者タイプ
        assignmentTable.getColumnModel().getColumn(2).setCellRenderer(centerRenderer); // リネン庫担当階
        for (int i = 3; i <= 6; i++) {
            assignmentTable.getColumnModel().getColumn(i).setCellRenderer(centerRenderer);
        }
        assignmentTable.getColumnModel().getColumn(7).setCellRenderer(htmlRenderer);   // 担当階・部屋詳細

        assignmentTable.getColumnModel().getColumn(0).setPreferredWidth(170);
        assignmentTable.getColumnModel().getColumn(1).setPreferredWidth(140);  // 作業者タイプ
        assignmentTable.getColumnModel().getColumn(2).setPreferredWidth(100);  // リネン庫担当階
        assignmentTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        assignmentTable.getColumnModel().getColumn(4).setPreferredWidth(80);
        assignmentTable.getColumnModel().getColumn(5).setPreferredWidth(90);
        assignmentTable.getColumnModel().getColumn(6).setPreferredWidth(80);
        assignmentTable.getColumnModel().getColumn(7).setPreferredWidth(500);

        JScrollPane scrollPane = new JScrollPane(assignmentTable);
        scrollPane.setPreferredSize(new Dimension(1200, 400));
        mainPanel.add(scrollPane, BorderLayout.CENTER);

        // ★追加: 複数解切り替えパネル（複数解がある場合のみ表示）
        JPanel southPanel = new JPanel(new BorderLayout());

        if (processingResult.hasMultipleSolutions()) {
            solutionNavigationPanel = createSolutionNavigationPanel();
            southPanel.add(solutionNavigationPanel, BorderLayout.NORTH);
        }

        // ★修正: 新しいボタンパネル
        JPanel buttonPanel = createNewButtonPanel();
        southPanel.add(buttonPanel, BorderLayout.CENTER);

        mainPanel.add(southPanel, BorderLayout.SOUTH);

        statusLabel = new JLabel("準備完了");
        statusLabel.setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
        add(statusLabel, BorderLayout.SOUTH);

        add(mainPanel, BorderLayout.CENTER);

        summaryPanel = createSummaryPanel();
        add(summaryPanel, BorderLayout.NORTH);

        setSize(1400, 800);
        setLocationRelativeTo(null);

        // この画面から開く設定ウィンドウ（ウォークイン・未割り当て等）の文字を自動で拡大
        UiScale.enlargeWindowsOwnedBy(this);
    }

    /**
     * ★修正版: サマリーパネルの作成（エコ清掃部屋数を常に表示）
     * ★修正: availableStaff → staff に変更
     * ★追加: 複数解の情報を表示
     */
    private JPanel createSummaryPanel() {
        JPanel panel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        panel.setBorder(BorderFactory.createTitledBorder("サマリー"));

        int actualTotalRooms = 0;
        int actualStaffCount = 0;

        if (processingResult.cleaningDataObj != null) {
            actualTotalRooms = processingResult.cleaningDataObj.totalMainRooms +
                    processingResult.cleaningDataObj.totalAnnexRooms;

            if (processingResult.optimizationResult != null &&
                    processingResult.optimizationResult.config != null) {
                // ★修正: availableStaff → staff
                actualStaffCount = processingResult.optimizationResult.config.staff.size();
            } else {
                actualStaffCount = staffDataMap.size();
            }
        } else {
            actualTotalRooms = staffDataMap.values().stream()
                    .mapToInt(s -> s.totalRooms)
                    .sum();
            actualStaffCount = staffDataMap.size();
        }

        double avgRooms = actualStaffCount > 0 ?
                (double) actualTotalRooms / actualStaffCount : 0;

        panel.add(new JLabel(String.format("総部屋数: %d | ", actualTotalRooms)));
        panel.add(new JLabel(String.format("スタッフ数: %d | ", actualStaffCount)));
        panel.add(new JLabel(String.format("平均部屋数: %.1f", avgRooms)));

        // ★追加: 複数解の場合は現在の解番号を表示
        if (processingResult.hasMultipleSolutions()) {
            JLabel solutionLabel = new JLabel(String.format(" | 解 %d/%d",
                    currentSolutionIndex + 1, processingResult.totalSolutionCount));
            solutionLabel.setForeground(new java.awt.Color(0, 100, 200));
            solutionLabel.setFont(solutionLabel.getFont().deriveFont(java.awt.Font.BOLD));
            panel.add(solutionLabel);
        }

        // 残し部屋数表示（★修正: 未割り当て発の残し部屋も合算して表示）
        int totalExcludedCount = excludedRooms.size() + unassignedExcludedRooms.size();
        if (totalExcludedCount > 0) {
            panel.add(new JLabel(String.format(" | 残し部屋: %d室", totalExcludedCount)));
        }

        if (staffDataMap.size() != actualStaffCount) {
            panel.add(new JLabel(String.format(" (割当済: %d人)", staffDataMap.size())));
        }

        if (processingResult.cleaningDataObj != null) {
            panel.add(new JLabel(" | "));

            // ★修正: エコ清掃部屋の建物別集計
            int mainEcoRooms = countEcoRoomsInBuilding(true);   // 本館のエコ部屋数
            int annexEcoRooms = countEcoRoomsInBuilding(false); // 別館のエコ部屋数

            // ★修正: 本館表示（エコ部屋数を内訳として常に表示）
            panel.add(new JLabel(String.format("本館: %d室（内エコ；%d）",
                    processingResult.cleaningDataObj.totalMainRooms, mainEcoRooms)));

            // ★修正: 別館表示（エコ部屋数を内訳として常に表示）
            panel.add(new JLabel(String.format(" 別館: %d室（内エコ；%d）",
                    processingResult.cleaningDataObj.totalAnnexRooms, annexEcoRooms)));

            // 故障部屋数表示
            if (processingResult.cleaningDataObj.totalBrokenRooms > 0) {
                panel.add(new JLabel(String.format(" 故障: %d室",
                        processingResult.cleaningDataObj.totalBrokenRooms)));
            }
        }

        // 読みやすさのためサマリーの文字を拡大（太字などのスタイルは維持）
        for (Component c : panel.getComponents()) {
            c.setFont(c.getFont().deriveFont(15f));
        }

        return panel;
    }

    /**
     * ★追加: エコ清掃部屋を建物別に集計するメソッド
     *
     * @param isMainBuilding true=本館、false=別館
     * @return 指定建物のエコ清掃部屋数
     */
    private int countEcoRoomsInBuilding(boolean isMainBuilding) {
        if (processingResult.cleaningDataObj == null ||
                processingResult.cleaningDataObj.ecoRooms == null) {
            return 0;
        }

        int count = 0;
        for (FileProcessor.Room ecoRoom : processingResult.cleaningDataObj.ecoRooms) {
            // 部屋番号から階数を抽出（例：201 → 2階）
            int floor = extractFloorFromRoomNumber(ecoRoom.roomNumber);

            // 建物判定（10階以下は本館、11階以上は別館）
            boolean roomIsMainBuilding = (floor <= 10);

            if (roomIsMainBuilding == isMainBuilding) {
                count++;
            }
        }

        return count;
    }

    /**
     * 部屋番号から階数を抽出
     * @param roomNumber 部屋番号（例："201", "1201"）
     * @return 階数（例：2, 12）
     */
    private int extractFloorFromRoomNumber(String roomNumber) {
        try {
            // 数字以外を削除
            String numericPart = roomNumber.replaceAll("[^0-9]", "");

            if (numericPart.isEmpty()) {
                return 1; // デフォルト
            }

            // 3桁の数字（本館）- 例：201 → 2階
            if (numericPart.length() == 3) {
                return Integer.parseInt(numericPart.substring(0, 1));
            }
            // 4桁の数字で10で始まる場合（本館10階）- 例：1001 → 10階
            else if (numericPart.length() == 4 && numericPart.startsWith("10")) {
                return 10;
            }
            // 4桁の数字（別館）- 例：1201 → 12階
            else if (numericPart.length() == 4) {
                return Integer.parseInt(numericPart.substring(0, 2));
            }
            // その他の場合
            else if (numericPart.length() >= 2) {
                // 最初の1～2桁を階数として取得
                if (numericPart.length() >= 3) {
                    return Integer.parseInt(numericPart.substring(0, numericPart.length() - 2));
                } else {
                    return Integer.parseInt(numericPart.substring(0, 1));
                }
            }

            return 1; // デフォルト
        } catch (NumberFormatException e) {
            // エラー時のデフォルト
            return 1;
        }
    }

    /**
     * ★追加: 解切り替えパネルを作成
     */
    private JPanel createSolutionNavigationPanel() {
        JPanel panel = new JPanel(new FlowLayout(FlowLayout.CENTER, 15, 5));
        panel.setBorder(BorderFactory.createTitledBorder("解の切り替え"));
        panel.setBackground(new java.awt.Color(230, 245, 255)); // 薄い青色の背景

        // 前の解ボタン
        prevSolutionButton = new JButton("◀ 前の解");
        prevSolutionButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        prevSolutionButton.addActionListener(e -> showPreviousSolution());
        prevSolutionButton.setEnabled(false); // 最初は無効
        panel.add(prevSolutionButton);

        // 解のインデックス表示
        solutionIndexLabel = new JLabel(String.format("解 %d / %d",
                currentSolutionIndex + 1, processingResult.totalSolutionCount));
        solutionIndexLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 14));
        solutionIndexLabel.setBorder(BorderFactory.createEmptyBorder(0, 20, 0, 20));
        panel.add(solutionIndexLabel);

        // 次の解ボタン
        nextSolutionButton = new JButton("次の解 ▶");
        nextSolutionButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        nextSolutionButton.addActionListener(e -> showNextSolution());
        nextSolutionButton.setEnabled(processingResult.totalSolutionCount > 1);
        panel.add(nextSolutionButton);

        // 説明ラベル
        JLabel helpLabel = new JLabel("（気に入る解が見つかるまで切り替えてください）");
        helpLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 11));
        helpLabel.setForeground(java.awt.Color.GRAY);
        panel.add(helpLabel);

        return panel;
    }

    /**
     * ★追加: 前の解を表示
     * ★★解ごと編集保持: 切り替え前に現在の解の編集状態を自動保存する
     */
    private void showPreviousSolution() {
        if (currentSolutionIndex > 0) {
            saveCurrentSolutionEdits();
            currentSolutionIndex--;
            switchToSolution(currentSolutionIndex);
        }
    }

    /**
     * ★追加: 次の解を表示
     * ★★解ごと編集保持: 切り替え前に現在の解の編集状態を自動保存する
     */
    private void showNextSolution() {
        if (currentSolutionIndex < processingResult.totalSolutionCount - 1) {
            saveCurrentSolutionEdits();
            currentSolutionIndex++;
            switchToSolution(currentSolutionIndex);
        }
    }

    /**
     * ★★解ごと編集保持: 現在表示中の解の編集状態をスナップショットとして保存する。
     * 部屋移動・部屋交換・スタッフ入れ替え・残し部屋（通常／未割り当て発）が保存対象。
     * 備考（roomRemarksMap）は従来どおり全解共通のため保存対象外。
     */
    private void saveCurrentSolutionEdits() {
        if (currentAssignments == null || staffDataMap == null
                || detailedRoomAssignments == null) {
            return;
        }
        solutionEditStates.put(currentSolutionIndex, new SolutionEditState(
                currentAssignments, staffDataMap, detailedRoomAssignments,
                excludedRooms, unassignedExcludedRooms));
    }

    /**
     * ★追加: 指定した解に切り替え
     */
    private void switchToSolution(int solutionIndex) {
        if (processingResult.multiOptimizationResult == null) {
            return;
        }

        // 現在のインデックスを更新
        currentSolutionIndex = solutionIndex;
        processingResult.setCurrentSolutionIndex(solutionIndex);

        // ★★解ごと編集保持: 保存済みの編集状態があれば復元する。
        // 復元時は再構築・部屋番号再割り当て・残し部屋クリアをスキップする
        // （実行すると保存した編集内容が消えるため）。
        SolutionEditState saved = solutionEditStates.get(solutionIndex);
        if (saved != null) {
            currentAssignments = new ArrayList<>(saved.assignments);
            staffDataMap = new HashMap<>(saved.staffData);
            detailedRoomAssignments = new HashMap<>(saved.detailedRooms);
            excludedRooms = new HashSet<>(saved.excluded);
            unassignedExcludedRooms = new HashSet<>(saved.unassignedExcluded);
            // ★エコ変更: 保存後にエコ変更・取り消しがあっても現在の状態に合わせる
            reconcileEcoRooms(staffDataMap.values());
        } else {
            // 初回表示: 従来どおりの作り直し（既存動作のまま）

            // 新しい解のassignmentsを取得
            List<AdaptiveRoomOptimizer.StaffAssignment> newAssignments =
                    processingResult.multiOptimizationResult.getAssignments(solutionIndex);

            // currentAssignmentsを更新
            currentAssignments = new ArrayList<>(newAssignments);

            // staffDataMapを再構築
            rebuildStaffDataMap(newAssignments);

            // 部屋番号を再割り当て
            if (roomAssigner != null) {
                assignRoomNumbers();
            }

            // 残し部屋をリセット
            excludedRooms.clear();
            unassignedExcludedRooms.clear();  // ★新規: 未割り当て発の残し部屋もリセット

            // ★残し部屋(事前設定): 事前除外部屋は解切り替え後も残し部屋として維持する
            seedPreExcludedRooms();
        }

        // テーブルを更新
        loadAssignmentData();

        // サマリーパネルを更新
        updateSummaryPanel();

        // ナビゲーションボタンの状態を更新
        updateNavigationButtons();

        // ステータス表示
        statusLabel.setText(String.format("解 %d に切り替えました", solutionIndex + 1));
    }

    /**
     * ★追加: staffDataMapを再構築
     */
    private void rebuildStaffDataMap(List<AdaptiveRoomOptimizer.StaffAssignment> assignments) {
        staffDataMap.clear();
        detailedRoomAssignments.clear();

        if (processingResult.optimizationResult != null) {
            for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
                AdaptiveRoomOptimizer.BathCleaningType bathType =
                        processingResult.optimizationResult.config.bathAssignments.getOrDefault(
                                assignment.staff.name,
                                AdaptiveRoomOptimizer.BathCleaningType.NONE);

                String constraintType = getConstraintType(assignment.staff.name);
                staffDataMap.put(assignment.staff.name, new StaffData(assignment, bathType, constraintType));
            }
        }
    }

    /**
     * ★追加: サマリーパネルを更新
     */
    private void updateSummaryPanel() {
        Container parent = summaryPanel.getParent();
        if (parent != null) {
            parent.remove(summaryPanel);
            summaryPanel = createSummaryPanel();
            parent.add(summaryPanel, BorderLayout.NORTH);
            parent.revalidate();
            parent.repaint();
        }
    }

    /**
     * ★追加: ナビゲーションボタンの状態を更新
     */
    private void updateNavigationButtons() {
        if (prevSolutionButton != null) {
            prevSolutionButton.setEnabled(currentSolutionIndex > 0);
        }
        if (nextSolutionButton != null) {
            nextSolutionButton.setEnabled(currentSolutionIndex < processingResult.totalSolutionCount - 1);
        }
        if (solutionIndexLabel != null) {
            solutionIndexLabel.setText(String.format("解 %d / %d",
                    currentSolutionIndex + 1, processingResult.totalSolutionCount));
        }
    }

    /**
     * 修正版ボタンパネル作成（残し部屋設定ボタン追加）
     */
    private JPanel createNewButtonPanel() {
        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 10));

        // ★新規: 未割り当てボタン（スタッフ入れ替えの左隣）
        JButton unassignedRoomsButton = new JButton("未割り当て");
        unassignedRoomsButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        unassignedRoomsButton.setBackground(new java.awt.Color(255, 150, 150));
        unassignedRoomsButton.addActionListener(e -> showUnassignedRoomsDialog());
        buttonPanel.add(unassignedRoomsButton);

        // ★新規: ウォークインボタン（ウォークイン部屋をスタッフへ割り振る）
        JButton walkInButton = new JButton("ウォークイン");
        walkInButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        walkInButton.setBackground(new java.awt.Color(150, 200, 255));  // 青系の色
        walkInButton.addActionListener(e -> showWalkInDialog());
        buttonPanel.add(walkInButton);

        // スタッフ入れ替えボタン
        JButton swapStaffButton = new JButton("スタッフ入れ替え");
        swapStaffButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        swapStaffButton.addActionListener(e -> showStaffSwapDialog());
        buttonPanel.add(swapStaffButton);
        // ★スタッフ名変更ボタン
        JButton renameStaffButton = new JButton("スタッフ名変更");
        renameStaffButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        renameStaffButton.addActionListener(e -> {
            int selectedRow = assignmentTable.getSelectedRow();
            if (selectedRow >= 0) {
                showStaffRenameDialog((String) tableModel.getValueAt(selectedRow, 0));
            } else {
                JOptionPane.showMessageDialog(this,
                        "スタッフを選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
            }
        });
        buttonPanel.add(renameStaffButton);
        // 部屋詳細編集ボタン
        JButton editRoomDetailsButton = new JButton("部屋詳細編集");
        editRoomDetailsButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        editRoomDetailsButton.addActionListener(e -> {
            int selectedRow = assignmentTable.getSelectedRow();
            if (selectedRow >= 0) {
                String staffName = (String) tableModel.getValueAt(selectedRow, 0);
                showRoomDetailEditor(staffName);
            } else {
                JOptionPane.showMessageDialog(this,
                        "スタッフを選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
            }
        });
        buttonPanel.add(editRoomDetailsButton);

        // ★エコ変更: 割り振り済みの通常清掃部屋をエコ清掃に変更（取り消しも可）
        JButton ecoChangeButton = new JButton("エコ変更");
        ecoChangeButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        ecoChangeButton.setBackground(new java.awt.Color(190, 215, 255)); // 薄い青
        ecoChangeButton.addActionListener(e -> showEcoChangeDialog());
        buttonPanel.add(ecoChangeButton);

        // ★新規: 残し部屋設定ボタン（ポイント再計算の代わり）
        JButton excludeRoomsButton = new JButton("残し部屋設定");
        excludeRoomsButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        excludeRoomsButton.setBackground(new java.awt.Color(255, 200, 100)); // オレンジ系の色
        excludeRoomsButton.addActionListener(e -> showExcludedRoomsDialog());
        buttonPanel.add(excludeRoomsButton);

        // ★新規: 部屋割り振り設定ボタン
        JButton roomDistributionButton = new JButton("部屋割り振り設定");
        roomDistributionButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        roomDistributionButton.setBackground(new java.awt.Color(150, 200, 255)); // 青系の色
        roomDistributionButton.addActionListener(e -> showRoomDistributionDialog());
        buttonPanel.add(roomDistributionButton);

        // ★新規: 備考設定ボタン
        JButton remarksButton = new JButton("備考設定");
        remarksButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        remarksButton.setBackground(new java.awt.Color(200, 230, 180)); // 緑系の色
        remarksButton.addActionListener(e -> showRemarksDialog());
        buttonPanel.add(remarksButton);

        buttonPanel.add(Box.createHorizontalStrut(20));

        // ★削除: 「Excel出力」ボタンは「指示書出力」に一本化したため削除

        // ★新規: 清掃指示書（原本）のコピーへ「本日清掃」タブを出力するボタン
        JButton instructionExportButton = new JButton("指示書出力");
        instructionExportButton.addActionListener(e -> exportToInstructionTemplate());
        buttonPanel.add(instructionExportButton);

        JButton finishButton = new JButton("完了");
        finishButton.addActionListener(e -> finishEditing());
        buttonPanel.add(finishButton);

        return buttonPanel;
    }

    /**
     * ★新規: 備考設定ダイアログを表示
     * 現在スタッフに割り振られている部屋（清掃部屋）のみを対象とする
     */
    private void showRemarksDialog() {
        // 現在割り振られている部屋を収集
        List<StaffData> sortedStaff = getSortedStaffList();
        List<Object[]> roomEntries = new ArrayList<>();  // [0]=スタッフ名, [1]=Room

        for (StaffData staff : sortedStaff) {
            if (staff.detailedRoomsByFloor == null) continue;
            for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                for (FileProcessor.Room room : rooms) {
                    roomEntries.add(new Object[]{displayName(staff.name), room});
                }
            }
        }

        if (roomEntries.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "割り当てられている部屋がありません", "備考設定",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        // ★修正: 本館→別館、部屋番号順（数値）にソート
        roomEntries.sort(Comparator
                .comparingInt((Object[] e) ->
                        "本館".equals(((FileProcessor.Room) e[1]).building) ? 0 : 1)
                .thenComparingInt(e ->
                        roomNumberSortKey(((FileProcessor.Room) e[1]).roomNumber))
                .thenComparing(e -> ((FileProcessor.Room) e[1]).roomNumber));

        // テーブルモデル作成（備考列のみ編集可能）
        String[] columnNames = {"建物", "部屋番号", "担当", "部屋タイプ", "エコ", "備考"};
        DefaultTableModel remarksModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 5;  // 備考列のみ編集可能
            }
        };

        for (Object[] entry : roomEntries) {
            String staffName = (String) entry[0];
            FileProcessor.Room room = (FileProcessor.Room) entry[1];
            String ecoDisplay = "";
            if (room.isEcoClean) {
                ecoDisplay = "エコドア".equals(room.ecoStatus) ? "エコドア入室禁止" : "エコ清掃";
            }
            remarksModel.addRow(new Object[]{
                    room.building,
                    room.roomNumber,
                    staffName,
                    detailedType(room),
                    ecoDisplay,
                    roomRemarksMap.getOrDefault(room.roomNumber, "")
            });
        }

        JTable remarksTable = new JTable(remarksModel);
        remarksTable.setRowHeight(22);
        // フォーカスが外れたら編集内容を確定する（OKボタン押下時の入力漏れ防止）
        remarksTable.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        remarksTable.getColumnModel().getColumn(0).setPreferredWidth(60);
        remarksTable.getColumnModel().getColumn(1).setPreferredWidth(70);
        remarksTable.getColumnModel().getColumn(2).setPreferredWidth(100);
        remarksTable.getColumnModel().getColumn(3).setPreferredWidth(70);
        remarksTable.getColumnModel().getColumn(4).setPreferredWidth(110);
        remarksTable.getColumnModel().getColumn(5).setPreferredWidth(250);

        JScrollPane scrollPane = new JScrollPane(remarksTable);
        scrollPane.setPreferredSize(new Dimension(650, 450));

        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.add(new JLabel("備考を入力してください（空欄にすると備考を削除します）"),
                BorderLayout.NORTH);
        panel.add(scrollPane, BorderLayout.CENTER);

        int result = JOptionPane.showConfirmDialog(this, panel, "備考設定",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);

        if (result == JOptionPane.OK_OPTION) {
            // 編集中のセルがあれば確定
            if (remarksTable.isEditing()) {
                remarksTable.getCellEditor().stopCellEditing();
            }
            // 備考マップへ反映
            for (int i = 0; i < remarksModel.getRowCount(); i++) {
                String roomNumber = (String) remarksModel.getValueAt(i, 1);
                Object remarkObj = remarksModel.getValueAt(i, 5);
                String remark = remarkObj != null ? remarkObj.toString().trim() : "";
                if (remark.isEmpty()) {
                    roomRemarksMap.remove(roomNumber);
                } else {
                    roomRemarksMap.put(roomNumber, remark);
                }
            }
            // ★修正: 備考は担当階・部屋詳細には表示しないため、テーブル更新は不要
        }
    }

    /**
     * ★新規: 部屋番号の数値ソートキー（数字以外は除去。数値化できない場合は最後尾）
     */
    private static int roomNumberSortKey(String roomNumber) {
        try {
            String numericPart = roomNumber.replaceAll("[^0-9]", "");
            return numericPart.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(numericPart);
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    /**
     * ★修正: 残し部屋選択ダイアログを表示（元データを使用）
     */
    private void showExcludedRoomsDialog() {
        // ★修正: 元データ使用フラグ(true)を追加
        ExcludedRoomSelectionDialog dialog = new ExcludedRoomSelectionDialog(
                this, staffDataMap, excludedRooms, true);
        dialog.setVisible(true);

        if (dialog.getDialogResult()) {
            Set<String> newExcludedRooms = dialog.getSelectedExcludedRooms();

            // 残し部屋の変更を適用
            applyExcludedRooms(newExcludedRooms);

            statusLabel.setText(String.format("残し部屋設定完了: %d室を清掃対象から除外しました",
                    newExcludedRooms.size()));
        }
    }

    /**
     * 残し部屋設定の適用
     * ★修正: 元データから再構築することで、設定の解除も可能に
     */
    private void applyExcludedRooms(Set<String> newExcludedRooms) {
        this.excludedRooms = new HashSet<>(newExcludedRooms);

        // 各スタッフの部屋データを元データから再構築
        for (StaffData staff : staffDataMap.values()) {
            // 元データがない場合はスキップ
            if (staff.originalDetailedRoomsByFloor == null || staff.originalDetailedRoomsByFloor.isEmpty()) {
                continue;
            }

            Map<Integer, List<FileProcessor.Room>> updatedRooms = new HashMap<>();

            // 元データから残し部屋を除外してフィルタリング
            for (Map.Entry<Integer, List<FileProcessor.Room>> entry : staff.originalDetailedRoomsByFloor.entrySet()) {
                int floor = entry.getKey();
                List<FileProcessor.Room> rooms = entry.getValue();

                // 残し部屋以外をフィルタリング
                List<FileProcessor.Room> filteredRooms = rooms.stream()
                        .filter(room -> !excludedRooms.contains(room.roomNumber))
                        .collect(Collectors.toList());

                if (!filteredRooms.isEmpty()) {
                    updatedRooms.put(floor, filteredRooms);
                }
            }

            staff.detailedRoomsByFloor = updatedRooms;

            // フロア情報も更新
            staff.floors = new ArrayList<>(updatedRooms.keySet());
            Collections.sort(staff.floors);

            // ポイント再計算
            recalculateStaffPoints(staff);
        }

        // 画面更新
        refreshTable();
    }

    /**
     * ★新規: 部屋割り振り設定ダイアログを表示
     * 元の設定値を反映したダイアログを表示し、変更後に再最適化を実行
     */
    private void showRoomDistributionDialog() {
        if (processingResult == null || processingResult.cleaningDataObj == null) {
            JOptionPane.showMessageDialog(this,
                    "処理結果データがありません", "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        // ★修正: 元の設定値を取得（CPSATの結果ではなく、自分が設定した値）
        Map<String, NormalRoomDistributionDialog.StaffDistribution> originalDistribution = null;
        if (processingResult.optimizationResult != null &&
                processingResult.optimizationResult.config != null &&
                processingResult.optimizationResult.config.roomDistribution != null) {
            originalDistribution = processingResult.optimizationResult.config.roomDistribution;
        }

        if (originalDistribution == null || originalDistribution.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "元の部屋割り振り設定が見つかりません。\n" +
                            "最初から処理を実行してください。",
                    "エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // 部屋タイプ別の集計（ECOはCP-SATが自動配分するため通常室のみ）
        int totalMainSingleRooms = 0;
        int totalMainTwinRooms = 0;
        int totalAnnexSingleRooms = 0;
        int totalAnnexTwinRooms = 0;

        FileProcessor.CleaningData cleaningData = processingResult.cleaningDataObj;

        // 本館の部屋タイプ集計
        for (FileProcessor.Room room : cleaningData.mainRooms) {
            if (room.isEcoClean) continue; // ECOはスキップ
            if ("T".equals(room.roomType) || "NT".equals(room.roomType)) {
                totalMainTwinRooms++;
            } else {
                totalMainSingleRooms++;
            }
        }

        // 別館の部屋タイプ集計
        for (FileProcessor.Room room : cleaningData.annexRooms) {
            if (room.isEcoClean) continue; // ECOはスキップ
            if ("T".equals(room.roomType) || "NT".equals(room.roomType)) {
                totalAnnexTwinRooms++;
            } else {
                totalAnnexSingleRooms++;
            }
        }

        // ★修正: スタッフ名リストを元の設定値から取得（全スタッフを含む）
        List<String> staffNamesList = new ArrayList<>(originalDistribution.keySet());
        Collections.sort(staffNamesList);

        // ポイント制約リストを作成
        List<RoomAssignmentApplication.StaffPointConstraint> pointConstraints =
                createPointConstraintsList();

        // 大浴場清掃タイプを取得（bathAssignmentsから推定）
        AdaptiveRoomOptimizer.BathCleaningType bathType =
                AdaptiveRoomOptimizer.BathCleaningType.NORMAL;  // デフォルト
        if (processingResult.optimizationResult != null &&
                processingResult.optimizationResult.config != null &&
                processingResult.optimizationResult.config.bathAssignments != null) {
            for (AdaptiveRoomOptimizer.BathCleaningType type :
                    processingResult.optimizationResult.config.bathAssignments.values()) {
                if (type != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                    bathType = type;
                    break;
                }
            }
        }

        // ダイアログを表示（ECOはCP-SATが自動配分するため渡さない）
        NormalRoomDistributionDialog dialog = new NormalRoomDistributionDialog(
                this,
                totalMainSingleRooms,
                totalMainTwinRooms,
                totalAnnexSingleRooms,
                totalAnnexTwinRooms,
                pointConstraints,
                staffNamesList,
                bathType,
                originalDistribution);  // ★元の設定値を使用

        // ★★指定部屋: 候補（非ECOの通常清掃部屋）を設定
        dialog.setSpecifiableRooms(cleaningData.roomsToClean);

        // ★★追加: 「階別の手動割り当て」を使えるようにするため、在庫・利用可能階・既存割当を渡す
        try {
            // 在庫（階プルダウンの選択肢・検証用）
            Map<Integer, ManualFloorAssignmentDialog.FloorInv> manualInv =
                    ManualFloorAssignmentDialog.buildInventory(cleaningData);
            dialog.setManualInventory(manualInv);

            // 利用可能フロア（指定階バリデーション用）
            // ★注意: availableAnnexFloors は「内部キー（実階+20）」を入れる仕様
            //   （NormalRoomDistributionDialog 内部で f > 20 ? f - 20 : f により実階に変換される）
            Set<Integer> mainFloors = new HashSet<>();
            Set<Integer> annexFloors = new HashSet<>();
            for (Map.Entry<Integer, ManualFloorAssignmentDialog.FloorInv> en : manualInv.entrySet()) {
                ManualFloorAssignmentDialog.FloorInv fi = en.getValue();
                if (fi.isMain) {
                    mainFloors.add(fi.floorKey);
                } else {
                    annexFloors.add(fi.floorKey);
                }
            }
            dialog.setAvailableFloors(mainFloors, annexFloors);

            // ★★追加: リネン庫対象階の選択肢（未販売階含む全フロア）を設定
            //   清掃対象・故障・未販売・事前除外の全部屋からフロアを収集する
            Set<Integer> allMainFloorsForLinen = new HashSet<>();
            Set<Integer> allAnnexFloorsForLinen = new HashSet<>();
            java.util.List<java.util.List<FileProcessor.Room>> allRoomLists = Arrays.asList(
                    cleaningData.mainRooms, cleaningData.annexRooms,
                    cleaningData.brokenRooms, cleaningData.unsoldRooms,
                    cleaningData.preExcludedRooms);
            for (java.util.List<FileProcessor.Room> roomList : allRoomLists) {
                if (roomList == null) continue;
                for (FileProcessor.Room room : roomList) {
                    if (room.floor <= 0) continue;
                    if ("別館".equals(room.building)) {
                        allAnnexFloorsForLinen.add(room.floor);
                    } else {
                        allMainFloorsForLinen.add(room.floor);
                    }
                }
            }
            if (!allMainFloorsForLinen.isEmpty() || !allAnnexFloorsForLinen.isEmpty()) {
                dialog.setAllFloorsForLinen(allMainFloorsForLinen, allAnnexFloorsForLinen);
                // 現在の対象階（初回処理時またはこの画面での前回設定）を復元
                Set<Integer> currentTarget = AdaptiveRoomOptimizer.getLinenTargetFloors();
                if (currentTarget != null) {
                    dialog.setLinenTargetFloors(currentTarget);
                }
            }

            // 既存の割り当て状態を「階別の手動割り当て」の初期表示として構築
            Map<String, ManualFloorAssignmentDialog.StaffManual> initialLayout =
                    buildInitialManualLayout(manualInv);
            dialog.setInitialManualLayout(initialLayout);
        } catch (Exception ex) {
            // 失敗時は手動割り当て初期反映なしで続行（ダイアログ自体は使える）
            System.err.println("手動割り当ての初期化に失敗しました: " + ex.getMessage());
        }

        dialog.setVisible(true);

        if (dialog.getDialogResult()) {
            // ユーザーがOKを押した場合、新しい設定を適用
            Map<String, NormalRoomDistributionDialog.StaffDistribution> newDistribution =
                    dialog.getCurrentDistribution();

            // ★★追加: 「階別の手動割り当て」が実際に確定されたかを判定
            //   （setInitialManualLayout による初期反映だけでは true にならない）
            boolean useManual = dialog.isManualLayoutUsed();
            Map<String, ManualFloorAssignmentDialog.StaffManual> manualLayout =
                    dialog.getManualLayout();
            if (useManual && (manualLayout == null || manualLayout.isEmpty())) {
                useManual = false; // 念のため（手動レイアウトが空なら従来フロー）
            }

            // 変更確認メッセージ（手動確定時はCP-SATを使わない旨を表示）
            int confirm = JOptionPane.showConfirmDialog(this,
                    (useManual
                            ? "階別の手動割り当てで確定します（CP-SATは使いません）。\n" +
                            "この内容で反映しますか？\n\n"
                            : "部屋割り振り設定を変更しました。\n" +
                            "この設定で再最適化を実行しますか？\n\n")
                            + "（「いいえ」を選択すると変更は破棄されます）",
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                // ★★追加: リネン庫対象階の変更を最適化処理（CP-SAT・後処理）へ反映する
                //   （全フロア情報がない場合は null＝従来動作のまま）
                Set<Integer> newLinenTarget = dialog.getLinenTargetFloors();
                if (newLinenTarget != null) {
                    AdaptiveRoomOptimizer.setLinenTargetFloors(newLinenTarget);
                }

                // ★除外タイプ: スタッフごとの除外タイプを部屋番号確定（RoomNumberAssigner）へ反映する
                AdaptiveRoomOptimizer.setStaffExcludedRoomTypes(newDistribution,
                        processingResult != null && processingResult.cleaningDataObj != null
                                ? processingResult.cleaningDataObj.roomsToClean : null);
                // ★指定部屋: スタッフごとの「必ず清掃する部屋」を反映する
                AdaptiveRoomOptimizer.setStaffSpecifiedRooms(newDistribution,
                        processingResult != null && processingResult.cleaningDataObj != null
                                ? processingResult.cleaningDataObj.roomsToClean : null);

                if (useManual) {
                    // ★ CP-SATを通さず、手動レイアウトで確定
                    applyManualLayout(manualLayout, newDistribution);
                } else {
                    // ★ 従来どおりCP-SATで再最適化
                    applyNewDistribution(newDistribution);
                }
            }
        }
    }

    /**
     * ★★追加: 現在のスタッフ割り当て状態から「階別の手動割り当て」の初期レイアウトを構築。
     * staffDataMap.detailedRoomsByFloor の各部屋を S(シングル等)/T(ツイン)/Eco に分類し、
     * 階ごとの FloorAssign を作成する。リネン庫担当階も反映する。
     *
     * @param manualInv 階別在庫（本館/別館判定や floorKey の参照に使用）
     * @return スタッフ名 -> StaffManual のマップ
     */
    private Map<String, ManualFloorAssignmentDialog.StaffManual> buildInitialManualLayout(
            Map<Integer, ManualFloorAssignmentDialog.FloorInv> manualInv) {

        Map<String, ManualFloorAssignmentDialog.StaffManual> result = new HashMap<>();

        for (Map.Entry<String, StaffData> entry : staffDataMap.entrySet()) {
            String staffName = entry.getKey();
            StaffData staffData = entry.getValue();

            ManualFloorAssignmentDialog.StaffManual sm =
                    new ManualFloorAssignmentDialog.StaffManual(staffName);

            // リネン庫担当階セット（floorKey 一致で判定。本館はそのまま、別館は実階+20の floorKey）
            Set<Integer> linenFloorKeys = new HashSet<>();
            if (staffData.linenClosetFloors != null) {
                for (Integer f : staffData.linenClosetFloors) {
                    linenFloorKeys.add(f);
                }
            }

            int ecoTotal = 0;

            if (staffData.detailedRoomsByFloor != null) {
                // 階番号順に並べる
                List<Integer> sortedFloors = new ArrayList<>(staffData.detailedRoomsByFloor.keySet());
                Collections.sort(sortedFloors);

                for (Integer floorKey : sortedFloors) {
                    List<FileProcessor.Room> rooms = staffData.detailedRoomsByFloor.get(floorKey);
                    if (rooms == null || rooms.isEmpty()) continue;

                    int singleCount = 0;
                    int twinCount = 0;
                    int ecoCount = 0;

                    for (FileProcessor.Room room : rooms) {
                        if (room.isEcoClean) {
                            ecoCount++;
                        } else if ("T".equals(room.roomType)) {
                            twinCount++;
                        } else {
                            singleCount++;
                        }
                    }

                    // 本館/別館の判定（在庫から取得。無い場合は floorKey の値で簡易判定）
                    boolean isMain;
                    ManualFloorAssignmentDialog.FloorInv fi = manualInv.get(floorKey);
                    if (fi != null) {
                        isMain = fi.isMain;
                    } else {
                        isMain = (floorKey <= 20);  // フォールバック
                    }

                    // ★★★本館ツイン統合: 本館はS/T区別なしのため、ツインをシングル等へ合算
                    //   （手動割り当てダイアログの本館はS欄にまとめて入力する仕様に合わせる）
                    if (isMain && twinCount > 0) {
                        singleCount += twinCount;
                        twinCount = 0;
                    }

                    ManualFloorAssignmentDialog.FloorAssign fa =
                            new ManualFloorAssignmentDialog.FloorAssign(floorKey, isMain);
                    fa.singleCount = singleCount;
                    fa.twinCount = twinCount;
                    fa.ecoCount = ecoCount;
                    fa.linen = linenFloorKeys.contains(floorKey);
                    sm.rows.add(fa);

                    ecoTotal += ecoCount;
                }
            }

            // 担当外でもリネン庫だけ持っている階があれば、それも行として追加（部屋数0で）
            for (Integer linenKey : linenFloorKeys) {
                boolean alreadyAdded = false;
                for (ManualFloorAssignmentDialog.FloorAssign fa : sm.rows) {
                    if (fa.floorKey == linenKey) { alreadyAdded = true; break; }
                }
                if (!alreadyAdded) {
                    boolean isMain;
                    ManualFloorAssignmentDialog.FloorInv fi = manualInv.get(linenKey);
                    if (fi != null) {
                        isMain = fi.isMain;
                    } else {
                        isMain = (linenKey <= 20);
                    }
                    ManualFloorAssignmentDialog.FloorAssign fa =
                            new ManualFloorAssignmentDialog.FloorAssign(linenKey, isMain);
                    fa.linen = true;
                    sm.rows.add(fa);
                }
            }

            sm.ecoTotal = ecoTotal;
            result.put(staffName, sm);
        }

        return result;
    }

    /**
     * ★新規: 現在のスタッフ割り当て状態からStaffDistributionマップを作成
     */
    private Map<String, NormalRoomDistributionDialog.StaffDistribution> createCurrentDistribution() {
        Map<String, NormalRoomDistributionDialog.StaffDistribution> distribution = new HashMap<>();

        for (Map.Entry<String, StaffData> entry : staffDataMap.entrySet()) {
            String staffName = entry.getKey();
            StaffData staffData = entry.getValue();

            // 建物割り当ての判定
            String buildingAssignment;
            if (staffData.hasMainBuilding && staffData.hasAnnexBuilding) {
                buildingAssignment = "両方";
            } else if (staffData.hasMainBuilding) {
                buildingAssignment = "本館のみ";
            } else {
                buildingAssignment = "別館のみ";
            }

            // 大浴場清掃担当判定
            boolean isBathCleaning = staffData.bathCleaningType != null &&
                    staffData.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE;

            // StaffDistributionを作成
            NormalRoomDistributionDialog.StaffDistribution dist =
                    new NormalRoomDistributionDialog.StaffDistribution(
                            staffData.id,
                            staffData.name,
                            buildingAssignment,
                            0, // 後で設定
                            0, // 後で設定
                            staffData.constraintType,
                            isBathCleaning);

            // 部屋タイプ別にカウント
            int mainSingle = 0, mainTwin = 0, mainEco = 0;
            int annexSingle = 0, annexTwin = 0, annexEco = 0;

            for (Map.Entry<Integer, List<FileProcessor.Room>> floorEntry : staffData.detailedRoomsByFloor.entrySet()) {
                int floor = floorEntry.getKey();
                boolean isMainBuilding = floor <= 10;

                for (FileProcessor.Room room : floorEntry.getValue()) {
                    if (room.isEco || room.isEcoClean) {
                        if (isMainBuilding) {
                            mainEco++;
                        } else {
                            annexEco++;
                        }
                    } else if (isTwinRoomType(room.roomType)) {
                        // T/NT/ANT/ADT すべてツイン系として判定し、階数で本館/別館を決定
                        if (isMainBuilding) {
                            mainTwin++;
                        } else {
                            annexTwin++;
                        }
                    } else {
                        if (isMainBuilding) {
                            mainSingle++;
                        } else {
                            annexSingle++;
                        }
                    }
                }
            }

            dist.mainSingleAssignedRooms = mainSingle;
            dist.mainTwinAssignedRooms = mainTwin;
            dist.mainEcoAssignedRooms = mainEco;
            dist.annexSingleAssignedRooms = annexSingle;
            dist.annexTwinAssignedRooms = annexTwin;
            dist.annexEcoAssignedRooms = annexEco;
            dist.updateTotal();

            // ★追加: 備品発注担当フラグを引き継ぐ（再最適化時に-6を再適用するため）
            dist.isSuppliesOrder = staffData.isSuppliesOrder;

            distribution.put(staffName, dist);
        }

        return distribution;
    }

    /**
     * ★新規: ポイント制約リストを作成
     * ※PointConstraintにはconstraintTypeのみが保持されているため、
     * 詳細な数値は元のroomDistributionから推定
     */
    private List<RoomAssignmentApplication.StaffPointConstraint> createPointConstraintsList() {
        List<RoomAssignmentApplication.StaffPointConstraint> constraints = new ArrayList<>();

        if (processingResult.optimizationResult == null ||
                processingResult.optimizationResult.config == null) {
            return constraints;
        }

        // 元のroomDistributionを取得（制約の詳細情報として使用）
        Map<String, NormalRoomDistributionDialog.StaffDistribution> roomDist =
                processingResult.optimizationResult.config.roomDistribution;

        // ★修正: 処理済みスタッフ名を追跡（重複防止用）
        Set<String> processedStaff = new HashSet<>();

        // 1. pointConstraints に登録されているスタッフを処理
        if (processingResult.optimizationResult.config.pointConstraints != null) {
            for (Map.Entry<String, AdaptiveRoomOptimizer.PointConstraint> entry :
                    processingResult.optimizationResult.config.pointConstraints.entrySet()) {

                String staffName = entry.getKey();
                AdaptiveRoomOptimizer.PointConstraint pc = entry.getValue();
                StaffData staffData = staffDataMap.get(staffName);

                if (staffData != null) {
                    RoomAssignmentApplication.StaffPointConstraint.ConstraintType cType;
                    RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment bType =
                            RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.BOTH;
                    double upperLimit = 0, lowerMin = 0, lowerMax = 0;

                    boolean isBathCleaning = staffData.bathCleaningType != null &&
                            staffData.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE;

                    // constraintTypeから制約タイプを判定
                    switch (pc.constraintType) {
                        case "部屋数制限":
                            cType = RoomAssignmentApplication.StaffPointConstraint.ConstraintType.UPPER_LIMIT;
                            // roomDistributionから部屋数を取得して上限を推定
                            if (roomDist != null && roomDist.containsKey(staffName)) {
                                upperLimit = roomDist.get(staffName).getTotalRoomsWithEco();
                            }
                            break;
                        case "業者制限":
                        case "リライアンス用":
                            cType = RoomAssignmentApplication.StaffPointConstraint.ConstraintType.LOWER_RANGE;
                            // roomDistributionから部屋数を取得して範囲を推定
                            if (roomDist != null && roomDist.containsKey(staffName)) {
                                int totalRooms = roomDist.get(staffName).getTotalRoomsWithEco();
                                lowerMin = totalRooms;
                                lowerMax = totalRooms + 5;  // 余裕を持たせる
                            }
                            break;
                        default:
                            cType = RoomAssignmentApplication.StaffPointConstraint.ConstraintType.NONE;
                    }

                    // 建物割り当ての判定
                    if (staffData.hasMainBuilding && !staffData.hasAnnexBuilding) {
                        bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.MAIN_ONLY;
                    } else if (!staffData.hasMainBuilding && staffData.hasAnnexBuilding) {
                        bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.ANNEX_ONLY;
                    }

                    boolean isSupplies = staffData.isSuppliesOrder;
                    constraints.add(new RoomAssignmentApplication.StaffPointConstraint(
                            staffData.id, staffName, cType, bType,
                            upperLimit, lowerMin, lowerMax, isBathCleaning, isSupplies));
                    processedStaff.add(staffName);
                }
            }
        }

        // ★修正: 2. 大浴場清掃スタッフで、まだ処理されていないスタッフを追加
        //   pointConstraintsに含まれない「制限なし」の大浴場清掃スタッフが漏れていた問題を修正
        if (processingResult.optimizationResult.config.bathAssignments != null) {
            for (Map.Entry<String, AdaptiveRoomOptimizer.BathCleaningType> entry :
                    processingResult.optimizationResult.config.bathAssignments.entrySet()) {

                String staffName = entry.getKey();
                AdaptiveRoomOptimizer.BathCleaningType bathType = entry.getValue();

                // 既に処理済み、または大浴場清掃でないスタッフはスキップ
                if (processedStaff.contains(staffName) ||
                        bathType == AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                    continue;
                }

                StaffData staffData = staffDataMap.get(staffName);
                if (staffData != null) {
                    RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment bType =
                            RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.BOTH;

                    if (staffData.hasMainBuilding && !staffData.hasAnnexBuilding) {
                        bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.MAIN_ONLY;
                    } else if (!staffData.hasMainBuilding && staffData.hasAnnexBuilding) {
                        bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.ANNEX_ONLY;
                    }

                    constraints.add(new RoomAssignmentApplication.StaffPointConstraint(
                            staffData.id, staffName,
                            RoomAssignmentApplication.StaffPointConstraint.ConstraintType.NONE,
                            bType,
                            0, 0, 0,
                            true));  // ★大浴場清掃スタッフ
                    processedStaff.add(staffName);
                }
            }
        }

        // ★追加: 3. 備品発注担当スタッフで、まだ処理されていないスタッフを追加
        //   pointConstraintsに含まれない「制限なし」の備品発注担当が漏れないようにする
        for (Map.Entry<String, StaffData> entry : staffDataMap.entrySet()) {
            String staffName = entry.getKey();
            StaffData staffData = entry.getValue();

            if (processedStaff.contains(staffName) || !staffData.isSuppliesOrder) {
                continue;
            }

            RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment bType =
                    RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.BOTH;

            if (staffData.hasMainBuilding && !staffData.hasAnnexBuilding) {
                bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.MAIN_ONLY;
            } else if (!staffData.hasMainBuilding && staffData.hasAnnexBuilding) {
                bType = RoomAssignmentApplication.StaffPointConstraint.BuildingAssignment.ANNEX_ONLY;
            }

            constraints.add(new RoomAssignmentApplication.StaffPointConstraint(
                    staffData.id, staffName,
                    RoomAssignmentApplication.StaffPointConstraint.ConstraintType.NONE,
                    bType,
                    0, 0, 0,
                    false,   // 大浴場清掃ではない
                    true));  // ★備品発注担当
            processedStaff.add(staffName);
        }

        return constraints;
    }

    /**
     * ★新規: 新しい部屋割り振り設定を適用して再最適化
     */
    private void applyNewDistribution(Map<String, NormalRoomDistributionDialog.StaffDistribution> newDistribution) {
        try {
            // 処理中表示
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
            statusLabel.setText("再最適化を実行中...");

            // 1. FloorInfoを構築
            List<AdaptiveRoomOptimizer.FloorInfo> floors = buildFloorInfoFromCleaningData(
                    processingResult.cleaningDataObj);

            // 2. スタッフリストを取得
            List<FileProcessor.Staff> staffList = new ArrayList<>();
            for (StaffData sd : staffDataMap.values()) {
                staffList.add(new FileProcessor.Staff(sd.id, sd.name));
            }

            // 3. ポイント制約を取得
            List<RoomAssignmentApplication.StaffPointConstraint> pointConstraints =
                    createPointConstraintsList();

            // 4. 大浴場清掃タイプを取得（bathAssignmentsから推定）
            AdaptiveRoomOptimizer.BathCleaningType bathType =
                    AdaptiveRoomOptimizer.BathCleaningType.NORMAL;  // デフォルト
            if (processingResult.optimizationResult != null &&
                    processingResult.optimizationResult.config != null &&
                    processingResult.optimizationResult.config.bathAssignments != null) {
                // 大浴場清掃担当者がいれば、そのタイプを使用
                for (AdaptiveRoomOptimizer.BathCleaningType type :
                        processingResult.optimizationResult.config.bathAssignments.values()) {
                    if (type != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                        bathType = type;
                        break;
                    }
                }
            }

            // 5. 新しいAdaptiveLoadConfigを作成（新しいroomDistributionを使用）
            int totalRooms = processingResult.cleaningDataObj.totalMainRooms +
                    processingResult.cleaningDataObj.totalAnnexRooms;
            AdaptiveRoomOptimizer.AdaptiveLoadConfig newConfig =
                    AdaptiveRoomOptimizer.AdaptiveLoadConfig.createAdaptiveConfigWithBathSelection(
                            staffList,
                            totalRooms,
                            processingResult.cleaningDataObj.totalMainRooms,
                            processingResult.cleaningDataObj.totalAnnexRooms,
                            bathType,
                            pointConstraints,
                            newDistribution);  // ★新しい部屋割り振り設定

            // 6. 最適化を実行
            AdaptiveRoomOptimizer.AdaptiveOptimizer optimizer =
                    new AdaptiveRoomOptimizer.AdaptiveOptimizer(floors, newConfig);
            AdaptiveRoomOptimizer.MultiOptimizationResult multiResult =
                    optimizer.optimizeMultiple(processingResult.optimizationResult.targetDate);

            if (multiResult == null || multiResult.totalSolutionCount == 0) {
                throw new RuntimeException("最適化に失敗しました。解が見つかりませんでした。");
            }

            // 7. 結果を更新
            // 新しいProcessingResultを作成（既存のものを更新する代わりに）
            RoomAssignmentApplication.ProcessingResult newResult =
                    new RoomAssignmentApplication.ProcessingResult(
                            processingResult.cleaningDataObj,
                            multiResult,
                            new HashMap<>());

            // 8. currentAssignmentsを更新
            this.currentAssignments = new ArrayList<>(multiResult.getAssignments(0));
            this.processingResult = newResult;

            // 9. staffDataMapを再構築
            rebuildStaffDataMap();

            // ★エコ変更: 新しい解一式は現在のエコ変更を反映した部屋データで計算済み
            ecoChangedAtOptimization = new HashSet<>(ecoChanges.keySet());

            // 10. 部屋番号を再割り当て
            if (roomAssigner != null) {
                assignRoomNumbers();
            }

            // 11. 複数解ナビゲーションを更新
            // ★★解ごと編集保持: 解一式が新しくなったため編集スナップショットを全クリア
            solutionEditStates.clear();
            currentSolutionIndex = 0;
            updateNavigationButtons();

            // 12. 画面を更新
            refreshTable();

            setCursor(Cursor.getDefaultCursor());
            statusLabel.setText(String.format("再最適化完了: %d個の解が見つかりました",
                    multiResult.totalSolutionCount));

            JOptionPane.showMessageDialog(this,
                    String.format("再最適化が完了しました。\n\n" +
                                    "生成された解の数: %d個\n" +
                                    "解の切り替えで結果を確認できます。",
                            multiResult.totalSolutionCount),
                    "再最適化完了", JOptionPane.INFORMATION_MESSAGE);

            // ★追加: 未割当ECOの警告（ECO上限設定等により配りきれなかった場合）
            try {
                int unassignedEco = RoomAssignmentCPSATOptimizer.countUnassignedEco(
                        multiResult.getAssignments(0), floors);
                if (unassignedEco > 0) {
                    JOptionPane.showMessageDialog(this,
                            String.format("ECO %d室がどのスタッフにも割り振られていません。\n" +
                                            "ECO上限の設定がきつい可能性があります。\n" +
                                            "必要に応じて「通常清掃割り振り設定」のECO上限を見直してください。",
                                    unassignedEco),
                            "ECO未割当の警告", JOptionPane.WARNING_MESSAGE);
                }
            } catch (Exception ecoEx) {
                System.err.println("未割当ECOチェックに失敗: " + ecoEx.getMessage());
            }

            // ★★追加: リネン庫割り当ての通知
            //   清掃担当外の階（未販売階など）をリネン庫担当した場合や、
            //   リネン庫フロアが要求階数に対して不足した場合に知らせる
            try {
                java.util.List<String> linenWarns = AdaptiveRoomOptimizer.buildLinenFloorWarnings(
                        multiResult.getAssignments(0));
                if (!linenWarns.isEmpty()) {
                    JOptionPane.showMessageDialog(this,
                            "リネン庫フロアの割り当てに関するお知らせ:\n\n" +
                                    String.join("\n", linenWarns),
                            "リネン庫割り当ての通知", JOptionPane.WARNING_MESSAGE);
                }
            } catch (Exception linenEx) {
                System.err.println("リネン庫割り当て通知の作成に失敗: " + linenEx.getMessage());
            }

        } catch (Exception ex) {
            setCursor(Cursor.getDefaultCursor());
            statusLabel.setText("再最適化に失敗しました");
            JOptionPane.showMessageDialog(this,
                    "再最適化中にエラーが発生しました:\n" + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
            ex.printStackTrace();
        }
    }

    /**
     * ★★追加: 階別の手動割り当てを適用（CP-SATを通さず確定）。
     * applyNewDistribution と同じ後処理を行うが、optimizeMultiple の代わりに
     * ManualFloorAssignmentDialog.buildStaffAssignments(...) で割り当てを確定する。
     * 最初の処理フロー（RoomAssignmentApplication 側）の手動割り当てパスと同等。
     */
    private void applyManualLayout(
            Map<String, ManualFloorAssignmentDialog.StaffManual> manualLayout,
            Map<String, NormalRoomDistributionDialog.StaffDistribution> newDistribution) {
        try {
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
            statusLabel.setText("手動割り当てを反映中...");

            FileProcessor.CleaningData cleaningData = processingResult.cleaningDataObj;

            // 1. スタッフリスト（applyNewDistribution と同一の作り方）
            List<FileProcessor.Staff> staffList = new ArrayList<>();
            for (StaffData sd : staffDataMap.values()) {
                staffList.add(new FileProcessor.Staff(sd.id, sd.name));
            }

            // 2. ポイント制約
            List<RoomAssignmentApplication.StaffPointConstraint> pointConstraints =
                    createPointConstraintsList();

            // 3. 大浴場清掃タイプ（applyNewDistribution と同一の推定ロジック）
            AdaptiveRoomOptimizer.BathCleaningType bathType =
                    AdaptiveRoomOptimizer.BathCleaningType.NORMAL;  // デフォルト
            if (processingResult.optimizationResult != null &&
                    processingResult.optimizationResult.config != null &&
                    processingResult.optimizationResult.config.bathAssignments != null) {
                for (AdaptiveRoomOptimizer.BathCleaningType type :
                        processingResult.optimizationResult.config.bathAssignments.values()) {
                    if (type != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                        bathType = type;
                        break;
                    }
                }
            }

            // 4. Config（rebuildStaffDataMap が config.bathAssignments を参照するため必須）
            int totalRooms = cleaningData.totalMainRooms + cleaningData.totalAnnexRooms;
            AdaptiveRoomOptimizer.AdaptiveLoadConfig manualConfig =
                    AdaptiveRoomOptimizer.AdaptiveLoadConfig.createAdaptiveConfigWithBathSelection(
                            staffList,
                            totalRooms,
                            cleaningData.totalMainRooms,
                            cleaningData.totalAnnexRooms,
                            bathType,
                            pointConstraints,
                            newDistribution);

            // 5. ★ CP-SATを通さず、手動レイアウトで割り当てを確定（最初のフローと同一呼び出し）
            List<AdaptiveRoomOptimizer.StaffAssignment> manualAssignments =
                    ManualFloorAssignmentDialog.buildStaffAssignments(
                            manualLayout, cleaningData, staffList, newDistribution, bathType);

            // 6. 単一解の OptimizationResult / ProcessingResult を作成
            //    （processingResult を差し替える前に targetDate を取得して使用）
            AdaptiveRoomOptimizer.OptimizationResult manualResult =
                    new AdaptiveRoomOptimizer.OptimizationResult(
                            manualAssignments, manualConfig,
                            processingResult.optimizationResult.targetDate);
            RoomAssignmentApplication.ProcessingResult newResult =
                    new RoomAssignmentApplication.ProcessingResult(
                            cleaningData, manualResult, new HashMap<>());

            // 7. 後処理（applyNewDistribution の手順8〜12と同一）
            this.currentAssignments = new ArrayList<>(manualAssignments);
            this.processingResult = newResult;
            rebuildStaffDataMap();
            // ★エコ変更: 手動割り当ては現在のエコ変更を反映した状態で作成済み
            ecoChangedAtOptimization = new HashSet<>(ecoChanges.keySet());
            if (roomAssigner != null) {
                assignRoomNumbers();
            }
            // ★★解ごと編集保持: 解一式が入れ替わったため編集スナップショットを全クリア
            solutionEditStates.clear();
            currentSolutionIndex = 0;
            updateNavigationButtons();
            refreshTable();

            setCursor(Cursor.getDefaultCursor());
            statusLabel.setText("階別の手動割り当てを反映しました");
            JOptionPane.showMessageDialog(this,
                    "階別の手動割り当てを反映しました。\n（CP-SATは使用していません）",
                    "完了", JOptionPane.INFORMATION_MESSAGE);

        } catch (Exception ex) {
            setCursor(Cursor.getDefaultCursor());
            statusLabel.setText("手動割り当ての反映に失敗しました");
            JOptionPane.showMessageDialog(this,
                    "手動割り当ての反映中にエラーが発生しました:\n" + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
            ex.printStackTrace();
        }
    }

    /**
     * ★新規: CleaningDataからFloorInfoを構築
     */
    private List<AdaptiveRoomOptimizer.FloorInfo> buildFloorInfoFromCleaningData(
            FileProcessor.CleaningData cleaningData) {
        Map<Integer, Map<String, Integer>> floorData = new HashMap<>();
        Map<Integer, Integer> ecoData = new HashMap<>();
        Map<Integer, Boolean> buildingData = new HashMap<>();
        Map<Integer, Integer> checkoutData = new HashMap<>();  // ★追加: アウト清掃(status=2)室数
        Map<Integer, Integer> stayoverData = new HashMap<>();  // ★追加: 連泊(status=3)室数

        // 本館
        for (FileProcessor.Room room : cleaningData.mainRooms) {
            int floor = room.floor;
            buildingData.put(floor, true);

            // ★追加: アウト/連泊カウント
            if ("2".equals(room.roomStatus)) {
                checkoutData.merge(floor, 1, Integer::sum);
            } else if ("3".equals(room.roomStatus)) {
                stayoverData.merge(floor, 1, Integer::sum);
            }

            if (room.isEcoClean) {
                ecoData.merge(floor, 1, Integer::sum);
            } else {
                floorData.computeIfAbsent(floor, k -> new HashMap<>())
                        .merge(room.roomType, 1, Integer::sum);
            }
        }

        // 別館
        for (FileProcessor.Room room : cleaningData.annexRooms) {
            int floor = room.floor;
            buildingData.put(floor, false);

            // ★追加: アウト/連泊カウント
            if ("2".equals(room.roomStatus)) {
                checkoutData.merge(floor, 1, Integer::sum);
            } else if ("3".equals(room.roomStatus)) {
                stayoverData.merge(floor, 1, Integer::sum);
            }

            if (room.isEcoClean) {
                ecoData.merge(floor, 1, Integer::sum);
            } else {
                floorData.computeIfAbsent(floor, k -> new HashMap<>())
                        .merge(room.roomType, 1, Integer::sum);
            }
        }

        List<AdaptiveRoomOptimizer.FloorInfo> floors = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, Integer>> entry : floorData.entrySet()) {
            int floor = entry.getKey();
            Map<String, Integer> roomCounts = entry.getValue();
            int ecoRooms = ecoData.getOrDefault(floor, 0);
            boolean isMainBuilding = buildingData.getOrDefault(floor, true);
            int checkoutRooms = checkoutData.getOrDefault(floor, 0);  // ★追加
            int stayoverRooms = stayoverData.getOrDefault(floor, 0);  // ★追加

            floors.add(new AdaptiveRoomOptimizer.FloorInfo(
                    floor, roomCounts, ecoRooms, isMainBuilding, checkoutRooms, stayoverRooms));
        }

        // エコ部屋のみのフロアも追加
        for (Map.Entry<Integer, Integer> entry : ecoData.entrySet()) {
            int floor = entry.getKey();
            if (!floorData.containsKey(floor)) {
                boolean isMainBuilding = buildingData.getOrDefault(floor, true);
                int checkoutRooms = checkoutData.getOrDefault(floor, 0);  // ★追加
                int stayoverRooms = stayoverData.getOrDefault(floor, 0);  // ★追加
                floors.add(new AdaptiveRoomOptimizer.FloorInfo(
                        floor, new HashMap<>(), entry.getValue(), isMainBuilding, checkoutRooms, stayoverRooms));
            }
        }

        floors.sort(Comparator.comparingInt(f -> f.floorNumber));
        return floors;
    }

    /**
     * ★新規: staffDataMapを再構築
     */
    private void rebuildStaffDataMap() {
        Map<String, StaffData> newStaffDataMap = new HashMap<>();

        for (AdaptiveRoomOptimizer.StaffAssignment assignment : currentAssignments) {
            AdaptiveRoomOptimizer.BathCleaningType bathType =
                    processingResult.optimizationResult.config.bathAssignments.getOrDefault(
                            assignment.staff.name,
                            AdaptiveRoomOptimizer.BathCleaningType.NONE);

            String constraintType = getConstraintType(assignment.staff.name);

            newStaffDataMap.put(assignment.staff.name, new StaffData(assignment, bathType, constraintType));
        }

        this.staffDataMap = newStaffDataMap;
        this.excludedRooms.clear();  // 残し部屋設定をクリア
        this.unassignedExcludedRooms.clear();  // ★新規: 未割り当て発の残し部屋もクリア

        // ★残し部屋(事前設定): 事前除外部屋はリセット後も残し部屋として維持する
        seedPreExcludedRooms();
    }

    protected void assignRoomNumbers() {
        if (roomAssigner == null) return;

        // ★エコ変更: 解は「計算した時点のエコ状態」で室数が決まっているため、
        //   その状態の部屋データで部屋番号を割り当て、後から現在のエコ変更を反映する
        if (!ecoRoomPairs.isEmpty()) {
            roomAssigner = new RoomNumberAssigner(
                    ecoChangedAtOptimization.equals(ecoChanges.keySet())
                            ? processingResult.cleaningDataObj
                            : buildCleaningDataWithEco(ecoChangedAtOptimization));
        }

        Map<String, List<FileProcessor.Room>> assignments =
                roomAssigner.assignDetailedRooms(currentAssignments);

        for (Map.Entry<String, List<FileProcessor.Room>> entry : assignments.entrySet()) {
            String staffName = entry.getKey();
            List<FileProcessor.Room> rooms = entry.getValue();

            StaffData staffData = staffDataMap.get(staffName);
            if (staffData != null) {
                Map<Integer, List<FileProcessor.Room>> byFloor = rooms.stream()
                        .collect(Collectors.groupingBy(r -> r.floor));

                staffData.detailedRoomsByFloor = byFloor;

                // ★追加: 元データを保存（初回のみ）
                if (staffData.originalDetailedRoomsByFloor == null || staffData.originalDetailedRoomsByFloor.isEmpty()) {
                    staffData.originalDetailedRoomsByFloor = deepCopyRoomsByFloor(byFloor);
                }

                // ★追加: 拡張メトリクスを再計算
                staffData.calculateExtendedMetrics();
            }
        }

        // ★エコ変更: 現在のエコ変更を担当部屋へ反映
        reconcileEcoRooms(staffDataMap.values());
    }

    /**
     * ★エコ変更: スタッフに割り振られている通常清掃の部屋を選んでエコ清掃に変更するダイアログ。
     * エコ変更済みの部屋はチェック済みで表示し、チェックを外すと通常清掃に戻す。
     */
    private void showEcoChangeDialog() {
        // 対象: 割り振り済みの部屋のうち、元から通常清掃の部屋（エコ変更済みを含む）
        List<Object[]> rows = new ArrayList<>();
        for (StaffData staffData : getSortedStaffList()) {
            List<FileProcessor.Room> rooms = new ArrayList<>();
            for (List<FileProcessor.Room> floorRooms : staffData.detailedRoomsByFloor.values()) {
                rooms.addAll(floorRooms);
            }
            rooms.sort(Comparator.comparing(r -> r.roomNumber));
            for (FileProcessor.Room room : rooms) {
                boolean changed = ecoChanges.containsKey(room.roomNumber);
                if (room.isEco && !changed) {
                    continue; // 元からエコの部屋は対象外
                }
                FileProcessor.Room original = changed ? ecoRoomPairs.get(room.roomNumber)[0] : room;
                rows.add(new Object[]{
                        changed,
                        room.roomNumber,
                        room.building,
                        room.floor + "F",
                        original.rawRoomType != null ? original.rawRoomType : original.roomType,
                        displayName(staffData.name),
                        original.isDuvetChange ? "デュベ交換日（エコにするとデュベなし）" : ""
                });
            }
        }

        if (rows.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "エコに変更できる部屋がありません。", "エコ変更", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        String[] columns = {"エコにする", "部屋番号", "建物", "階", "タイプ", "担当スタッフ", "備考"};
        DefaultTableModel model = new DefaultTableModel(columns, 0) {
            @Override
            public Class<?> getColumnClass(int columnIndex) {
                return columnIndex == 0 ? Boolean.class : String.class;
            }

            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 0;
            }
        };
        for (Object[] row : rows) {
            model.addRow(row);
        }

        JTable table = new JTable(model);
        table.setRowHeight(25);
        table.setAutoCreateRowSorter(true);
        table.getColumnModel().getColumn(0).setPreferredWidth(80);
        table.getColumnModel().getColumn(1).setPreferredWidth(80);
        table.getColumnModel().getColumn(2).setPreferredWidth(60);
        table.getColumnModel().getColumn(3).setPreferredWidth(50);
        table.getColumnModel().getColumn(4).setPreferredWidth(70);
        table.getColumnModel().getColumn(5).setPreferredWidth(130);
        table.getColumnModel().getColumn(6).setPreferredWidth(260);

        JDialog dialog = new JDialog(this, "エコ変更", true);
        dialog.setLayout(new BorderLayout());

        JPanel infoPanel = new JPanel(new GridLayout(3, 1));
        infoPanel.setBorder(BorderFactory.createTitledBorder("通常清掃 → エコ清掃"));
        infoPanel.add(new JLabel(" エコ清掃にする部屋にチェックを入れてください。チェックを外すと通常清掃に戻ります。"));
        infoPanel.add(new JLabel(" 変更した部屋は担当スタッフのまま「エコ清掃」になり、部屋割り振り設定の室数・ECO上限にも反映されます。"));
        infoPanel.add(new JLabel(" デュベ交換日（〇）の部屋をエコにした場合はデュベ交換なしになります。"));

        JScrollPane scrollPane = new JScrollPane(table);
        scrollPane.setPreferredSize(new Dimension(760, 400));

        JPanel buttonPanel = new JPanel(new FlowLayout());
        JButton okButton = new JButton("OK");
        JButton cancelButton = new JButton("キャンセル");
        buttonPanel.add(okButton);
        buttonPanel.add(cancelButton);

        okButton.addActionListener(e -> {
            if (table.isEditing()) {
                table.getCellEditor().stopCellEditing();
            }
            Map<String, String> toEco = new LinkedHashMap<>();   // 部屋番号 → 担当スタッフ
            List<String> toNormal = new ArrayList<>();
            for (int i = 0; i < model.getRowCount(); i++) {
                boolean checked = Boolean.TRUE.equals(model.getValueAt(i, 0));
                String roomNumber = (String) model.getValueAt(i, 1);
                boolean changed = ecoChanges.containsKey(roomNumber);
                if (checked && !changed) {
                    toEco.put(roomNumber, (String) model.getValueAt(i, 5));
                } else if (!checked && changed) {
                    toNormal.add(roomNumber);
                }
            }
            if (toEco.isEmpty() && toNormal.isEmpty()) {
                dialog.dispose();
                return;
            }
            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("エコに変更: %d室\n通常清掃に戻す: %d室\n\nこの内容で反映しますか？\n" +
                                    "（エコ清掃データベースにも書き戻します）",
                            toEco.size(), toNormal.size()),
                    "エコ変更の確認", JOptionPane.YES_NO_OPTION);
            if (confirm != JOptionPane.YES_OPTION) {
                return;
            }
            if (applyEcoChanges(toEco, toNormal)) {
                dialog.dispose();
            }
        });
        cancelButton.addActionListener(e -> dialog.dispose());

        dialog.add(infoPanel, BorderLayout.NORTH);
        dialog.add(scrollPane, BorderLayout.CENTER);
        dialog.add(buttonPanel, BorderLayout.SOUTH);
        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    /**
     * ★エコ変更: エコ変更・取り消しを反映する（データベース → 割り振り設定 → 部屋データ → 画面の順）。
     *
     * @param toEco    エコにする部屋（部屋番号 → 担当スタッフ）
     * @param toNormal 通常清掃に戻す部屋
     * @return 反映できた場合 true（データベース書き込み失敗時は何も変更せず false）
     */
    private boolean applyEcoChanges(Map<String, String> toEco, List<String> toNormal) {
        // 1. データベースへ書き戻し（失敗したら何も変更しない）
        java.io.File dbFile = EcoDatabaseWriter.getDatabaseFile();
        java.time.LocalDate targetDate = processingResult.optimizationResult != null
                ? processingResult.optimizationResult.targetDate : null;
        Map<String, String> previousStatus = new HashMap<>();
        if (dbFile != null && targetDate != null) {
            Map<String, String> restoreMap = new HashMap<>();
            for (String roomNumber : toNormal) {
                EcoChange change = ecoChanges.get(roomNumber);
                if (change.dbWritten) {
                    restoreMap.put(roomNumber, change.dbPreviousStatus);
                }
            }
            try {
                EcoDatabaseWriter.restore(dbFile, targetDate, restoreMap);
                previousStatus = EcoDatabaseWriter.markEco(dbFile, targetDate, toEco.keySet());
            } catch (java.sql.SQLException ex) {
                JOptionPane.showMessageDialog(this,
                        "エコ清掃データベースへの書き込みに失敗しました。\n変更は反映していません。\n\n" + ex.getMessage(),
                        "エラー", JOptionPane.ERROR_MESSAGE);
                return false;
            }
        }

        // 2. 通常清掃に戻す（部屋割り振り設定の室数・ECO上限も元に戻す）
        for (String roomNumber : toNormal) {
            revertDistributionForEco(ecoChanges.remove(roomNumber));
        }

        // 3. エコに変更（担当スタッフの室数を減らし、ECO上限が設定されていれば増やす）
        for (Map.Entry<String, String> entry : toEco.entrySet()) {
            String roomNumber = entry.getKey();
            FileProcessor.Room original = findCleaningRoom(roomNumber);
            if (original == null) {
                continue;
            }
            ecoRoomPairs.computeIfAbsent(roomNumber,
                    k -> new FileProcessor.Room[]{original, original.asEcoClean()});

            EcoChange change = new EcoChange(entry.getValue());
            change.dbWritten = previousStatus.containsKey(roomNumber);
            change.dbPreviousStatus = previousStatus.get(roomNumber);
            adjustDistributionForEco(change, ecoRoomPairs.get(roomNumber)[0]);
            ecoChanges.put(roomNumber, change);
        }

        // 4. 部屋データ（清掃対象・エコ一覧）と全解の担当部屋に反映
        applyEcoRoomsToCleaningData();
        reconcileEcoRooms(staffDataMap.values());
        for (SolutionEditState state : solutionEditStates.values()) {
            reconcileEcoRooms(state.staffData.values());
        }

        // 5. 画面更新
        refreshTable();
        statusLabel.setText(String.format("エコ変更を反映しました（エコに変更 %d室・通常清掃に戻す %d室）",
                toEco.size(), toNormal.size()));

        if (dbFile == null) {
            JOptionPane.showMessageDialog(this,
                    "エコ清掃データベースが設定されていないため、画面上の割り当てにのみ反映しました。",
                    "エコ変更", JOptionPane.WARNING_MESSAGE);
        }
        return true;
    }

    /** ★エコ変更: 清掃対象の部屋を部屋番号で探す（エコ変更済みなら変更前の部屋を返す） */
    private FileProcessor.Room findCleaningRoom(String roomNumber) {
        FileProcessor.Room[] pair = ecoRoomPairs.get(roomNumber);
        if (pair != null) {
            return pair[0];
        }
        for (FileProcessor.Room room : processingResult.cleaningDataObj.roomsToClean) {
            if (room.roomNumber.equals(roomNumber)) {
                return room;
            }
        }
        return null;
    }

    /** ★エコ変更: 現在の解一式の元になった部屋割り振り設定（無ければ null） */
    private Map<String, NormalRoomDistributionDialog.StaffDistribution> getCurrentRoomDistribution() {
        if (processingResult.optimizationResult == null
                || processingResult.optimizationResult.config == null) {
            return null;
        }
        return processingResult.optimizationResult.config.roomDistribution;
    }

    /**
     * ★エコ変更: 担当スタッフの部屋割り振り設定から、エコにした部屋の分の室数を減らし、
     * ECO上限が設定されていれば（空欄=制限なし以外）その分増やす。
     * 本館は本館ツイン統合によりシングル等にまとめられているため、シングル等→ツインの順に減らす。
     */
    private void adjustDistributionForEco(EcoChange change, FileProcessor.Room room) {
        Map<String, NormalRoomDistributionDialog.StaffDistribution> distribution = getCurrentRoomDistribution();
        NormalRoomDistributionDialog.StaffDistribution sd =
                distribution != null ? distribution.get(change.staffName) : null;
        if (sd == null) {
            return;
        }

        boolean isTwin = "T".equals(room.roomType) || "NT".equals(room.roomType);
        if ("別館".equals(room.building)) {
            if (isTwin && sd.annexTwinAssignedRooms > 0) {
                sd.annexTwinAssignedRooms--;
                change.distributionField = "annexTwin";
            } else if (sd.annexSingleAssignedRooms > 0) {
                sd.annexSingleAssignedRooms--;
                change.distributionField = "annexSingle";
            } else if (sd.annexTwinAssignedRooms > 0) {
                sd.annexTwinAssignedRooms--;
                change.distributionField = "annexTwin";
            }
        } else {
            if (sd.mainSingleAssignedRooms > 0) {
                sd.mainSingleAssignedRooms--;
                change.distributionField = "mainSingle";
            } else if (sd.mainTwinAssignedRooms > 0) {
                sd.mainTwinAssignedRooms--;
                change.distributionField = "mainTwin";
            }
        }
        sd.updateTotal();

        if (sd.ecoUpperLimit >= 0) {
            sd.ecoUpperLimit++;
            change.ecoLimitRaised = true;
        }
    }

    /** ★エコ変更: adjustDistributionForEco で変更した室数・ECO上限を元に戻す */
    private void revertDistributionForEco(EcoChange change) {
        Map<String, NormalRoomDistributionDialog.StaffDistribution> distribution = getCurrentRoomDistribution();
        NormalRoomDistributionDialog.StaffDistribution sd =
                distribution != null ? distribution.get(change.staffName) : null;
        if (sd == null) {
            return;
        }

        if (change.distributionField != null) {
            switch (change.distributionField) {
                case "mainSingle": sd.mainSingleAssignedRooms++; break;
                case "mainTwin": sd.mainTwinAssignedRooms++; break;
                case "annexSingle": sd.annexSingleAssignedRooms++; break;
                case "annexTwin": sd.annexTwinAssignedRooms++; break;
                default: break;
            }
            sd.updateTotal();
        }
        if (change.ecoLimitRaised && sd.ecoUpperLimit > 0) {
            sd.ecoUpperLimit--;
        }
    }

    /** ★エコ変更: 指定したエコ変更の状態での部屋オブジェクトを返す（エコ変更対象外の部屋はそのまま） */
    private FileProcessor.Room ecoRoomFor(FileProcessor.Room room, Set<String> changedRooms) {
        FileProcessor.Room[] pair = ecoRoomPairs.get(room.roomNumber);
        if (pair == null) {
            return room;
        }
        return changedRooms.contains(room.roomNumber) ? pair[1] : pair[0];
    }

    /**
     * ★エコ変更: 部屋データ（清掃対象・エコ一覧）を現在のエコ変更に合わせる。
     * 部屋割り振り設定の通常室集計・再最適化・サマリーのエコ室数はこのデータを使う。
     */
    private void applyEcoRoomsToCleaningData() {
        FileProcessor.CleaningData data = processingResult.cleaningDataObj;
        Set<String> changed = ecoChanges.keySet();
        data.mainRooms.replaceAll(r -> ecoRoomFor(r, changed));
        data.annexRooms.replaceAll(r -> ecoRoomFor(r, changed));
        data.roomsToClean.replaceAll(r -> ecoRoomFor(r, changed));
        data.ecoRooms.removeIf(r -> ecoRoomPairs.containsKey(r.roomNumber));
        for (String roomNumber : changed) {
            data.ecoRooms.add(ecoRoomPairs.get(roomNumber)[1]);
        }
    }

    /** ★エコ変更: 指定したエコ変更の状態で部屋データを作り直す（部屋番号割り当て用） */
    private FileProcessor.CleaningData buildCleaningDataWithEco(Set<String> changedRooms) {
        FileProcessor.CleaningData data = processingResult.cleaningDataObj;
        List<FileProcessor.Room> mainRooms = new ArrayList<>();
        List<FileProcessor.Room> annexRooms = new ArrayList<>();
        List<FileProcessor.Room> ecoRooms = new ArrayList<>();
        for (FileProcessor.Room room : data.mainRooms) {
            mainRooms.add(ecoRoomFor(room, changedRooms));
        }
        for (FileProcessor.Room room : data.annexRooms) {
            annexRooms.add(ecoRoomFor(room, changedRooms));
        }
        for (FileProcessor.Room room : mainRooms) {
            if (room.isEcoClean) ecoRooms.add(room);
        }
        for (FileProcessor.Room room : annexRooms) {
            if (room.isEcoClean) ecoRooms.add(room);
        }
        return new FileProcessor.CleaningData(mainRooms, annexRooms, ecoRooms, data.brokenRooms,
                data.ecoWarnings, data.unsoldRooms, data.preExcludedRooms, data.lateOutRooms);
    }

    /**
     * ★エコ変更: スタッフの担当部屋を現在のエコ変更に合わせて差し替え、部屋数・換算値を再計算する。
     * 担当スタッフは変えず、部屋の「エコ／通常」だけを切り替える。
     */
    private void reconcileEcoRooms(Collection<StaffData> staffList) {
        if (ecoRoomPairs.isEmpty()) {
            return;
        }
        Set<String> changed = ecoChanges.keySet();
        for (StaffData staffData : staffList) {
            boolean updated = replaceEcoRooms(staffData.detailedRoomsByFloor, changed);
            replaceEcoRooms(staffData.originalDetailedRoomsByFloor, changed);
            if (updated) {
                staffData.calculateExtendedMetrics();
            }
        }
        if (detailedRoomAssignments != null) {
            for (List<FileProcessor.Room> rooms : detailedRoomAssignments.values()) {
                rooms.replaceAll(r -> ecoRoomFor(r, changed));
            }
        }
    }

    /** ★エコ変更: 階別の部屋リスト内の部屋を差し替える。差し替えがあれば true */
    private boolean replaceEcoRooms(Map<Integer, List<FileProcessor.Room>> roomsByFloor, Set<String> changed) {
        if (roomsByFloor == null) {
            return false;
        }
        boolean updated = false;
        for (List<FileProcessor.Room> rooms : roomsByFloor.values()) {
            for (int i = 0; i < rooms.size(); i++) {
                FileProcessor.Room current = rooms.get(i);
                FileProcessor.Room wanted = ecoRoomFor(current, changed);
                if (wanted != current) {
                    rooms.set(i, wanted);
                    updated = true;
                }
            }
        }
        return updated;
    }

    /**
     * ★追加: 部屋データのディープコピーを作成
     */
    private Map<Integer, List<FileProcessor.Room>> deepCopyRoomsByFloor(Map<Integer, List<FileProcessor.Room>> original) {
        Map<Integer, List<FileProcessor.Room>> copy = new HashMap<>();
        for (Map.Entry<Integer, List<FileProcessor.Room>> entry : original.entrySet()) {
            copy.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        return copy;
    }

    /**
     * スタッフ入れ替えダイアログ
     */
    private void showStaffSwapDialog() {
        if (staffDataMap.size() < 2) {
            JOptionPane.showMessageDialog(this,
                    "入れ替えには最低2人のスタッフが必要です", "エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JDialog dialog = new JDialog(this, "スタッフ入れ替え", true);
        dialog.setLayout(new BorderLayout());

        // メインパネル
        JPanel mainPanel = new JPanel(new GridBagLayout());
        mainPanel.setBorder(BorderFactory.createEmptyBorder(20, 20, 20, 20));
        GridBagConstraints gbc = new GridBagConstraints();

        // タイトル
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.gridwidth = 2;
        gbc.insets = new Insets(0, 0, 20, 0);
        JLabel titleLabel = new JLabel("担当部屋を完全に入れ替えるスタッフを選択してください", JLabel.CENTER);
        titleLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 14));
        mainPanel.add(titleLabel, gbc);

        // スタッフ選択コンボボックス
        String[] staffNames = staffDataMap.keySet().toArray(new String[0]);
        Arrays.sort(staffNames);

        gbc.gridwidth = 1;
        gbc.insets = new Insets(5, 5, 5, 5);

        // スタッフA
        gbc.gridx = 0;
        gbc.gridy = 1;
        mainPanel.add(new JLabel("スタッフA:"), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        JComboBox<String> staffACombo = new JComboBox<>(staffNames);
        applyStaffNameRenderer(staffACombo);
        mainPanel.add(staffACombo, gbc);

        // スタッフB
        gbc.gridx = 0;
        gbc.gridy = 2;
        gbc.fill = GridBagConstraints.NONE;
        mainPanel.add(new JLabel("スタッフB:"), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        JComboBox<String> staffBCombo = new JComboBox<>(staffNames);
        applyStaffNameRenderer(staffBCombo);
        if (staffNames.length > 1) {
            staffBCombo.setSelectedIndex(1); // 異なるスタッフを初期選択
        }
        mainPanel.add(staffBCombo, gbc);

        // ボタンパネル
        JPanel buttonPanel = new JPanel(new FlowLayout());
        JButton executeButton = new JButton("入れ替え実行");
        executeButton.addActionListener(e -> {
            String staffA = (String) staffACombo.getSelectedItem();
            String staffB = (String) staffBCombo.getSelectedItem();

            if (staffA.equals(staffB)) {
                JOptionPane.showMessageDialog(dialog,
                        "異なるスタッフを選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("「%s」と「%s」の担当を入れ替えますか？", displayName(staffA), displayName(staffB)),
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                swapStaffAssignments(staffA, staffB);
                refreshTable();
                dialog.dispose();
            }
        });

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> dialog.dispose());

        buttonPanel.add(executeButton);
        buttonPanel.add(cancelButton);

        dialog.add(mainPanel, BorderLayout.CENTER);
        dialog.add(buttonPanel, BorderLayout.SOUTH);

        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    /**
     * スタッフ割り当て入れ替え
     */
    private void swapStaffAssignments(String staffA, String staffB) {
        StaffData dataA = staffDataMap.get(staffA);
        StaffData dataB = staffDataMap.get(staffB);

        if (dataA == null || dataB == null) {
            statusLabel.setText("入れ替えエラー: スタッフデータが見つかりません");
            return;
        }

        // 名前とIDのみ入れ替え（部屋データ・リネン庫データはそのまま）
        String tempName = dataA.name;
        String tempId   = dataA.id;
        dataA.name = dataB.name;
        dataA.id   = dataB.id;
        dataB.name = tempName;
        dataB.id   = tempId;

        // staffDataMapのキーも入れ替え
        staffDataMap.remove(staffA);
        staffDataMap.remove(staffB);
        staffDataMap.put(dataA.name, dataA);
        staffDataMap.put(dataB.name, dataB);

        statusLabel.setText(String.format("「%s」と「%s」の名前を入れ替えました", displayName(dataA.name), displayName(dataB.name)));
    }

    /**
     * 建物情報更新
     */
    private void updateBuildingInfo(StaffData staff) {
        staff.hasMainBuilding = staff.floors.stream().anyMatch(f -> f <= 10);
        staff.hasAnnexBuilding = staff.floors.stream().anyMatch(f -> f > 10);
    }

    /**
     * detailedRoomsByFloorからroomsByFloorを再構築
     * エコ清掃部屋も本来の部屋タイプでポイント計算する
     */
    private void rebuildRoomsByFloor(StaffData staff) {
        staff.roomsByFloor.clear();

        for (Map.Entry<Integer, List<FileProcessor.Room>> entry : staff.detailedRoomsByFloor.entrySet()) {
            int floor = entry.getKey();
            List<FileProcessor.Room> rooms = entry.getValue();

            Map<String, Integer> roomCounts = new HashMap<>();
            int ecoRoomCount = 0;

            for (FileProcessor.Room room : rooms) {
                // 部屋タイプでカウント
                roomCounts.merge(room.roomType, 1, Integer::sum);
                // ★追加: エコ部屋をカウント
                if (room.isEco) {
                    ecoRoomCount++;
                }
            }

            // ★修正: エコ部屋数を正しく設定
            staff.roomsByFloor.put(floor, new AdaptiveRoomOptimizer.RoomAllocation(roomCounts, ecoRoomCount));
        }

        staff.floors = new ArrayList<>(staff.roomsByFloor.keySet());
        Collections.sort(staff.floors);
    }
    /**
     * リネン庫担当階の入力文字列をパース
     * 対応形式: "2F,8F" / "別1F,別2F" / "別館1F" / 空欄（担当なし）
     */
    private List<Integer> parseLinenClosetInput(String input) {
        List<Integer> floors = new ArrayList<>();
        if (input == null || input.trim().isEmpty()) return floors;
        String[] parts = input.split("[,、\\s]+");
        for (String part : parts) {
            part = part.trim();
            if (part.isEmpty()) continue;
            try {
                if (part.startsWith("別館") || part.startsWith("別")) {
                    String numStr = part.replaceAll("[^0-9]", "");
                    if (!numStr.isEmpty()) {
                        int f = Integer.parseInt(numStr) + 20;
                        floors.add(f);
                    }
                } else {
                    String numStr = part.replaceAll("[^0-9]", "");
                    if (!numStr.isEmpty()) {
                        floors.add(Integer.parseInt(numStr));
                    }
                }
            } catch (NumberFormatException e) {
                // 無効な入力はスキップ
            }
        }
        return floors;
    }

    /**
     * ポイント再計算メソッド
     */
    private void recalculateStaffPoints(StaffData staff) {
        // まずroomsByFloorを再構築
        rebuildRoomsByFloor(staff);

        int totalRooms = 0;

        // detailedRoomsByFloorから部屋数をカウント（エコ部屋は除外）
        if (!staff.detailedRoomsByFloor.isEmpty()) {
            for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                for (FileProcessor.Room room : rooms) {
                    if (!room.isEco) {
                        totalRooms++;
                    }
                }
            }
        } else {
            // フォールバック: roomsByFloorから計算
            for (AdaptiveRoomOptimizer.RoomAllocation allocation : staff.roomsByFloor.values()) {
                for (int count : allocation.roomCounts.values()) {
                    totalRooms += count;
                }
                // エコ部屋は含めない
            }
        }

        // 大浴場清掃の調整（部屋数換算で調整）
        double adjustment = 0;
        if (staff.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
            adjustment = staff.bathCleaningType.reduction;
        } else if (staff.isSuppliesOrder) {
            // ★追加: 備品発注担当の調整（-6室分を補正）
            adjustment = AdaptiveRoomOptimizer.SUPPLIES_ORDER_REDUCTION;
        }

        staff.totalRooms = totalRooms;
        staff.totalPoints = totalRooms + adjustment;  // 互換性のため
        staff.adjustedScore = totalRooms + adjustment;

        // 拡張メトリクスを再計算（ツイン数、エコ数、換算値）
        staff.calculateExtendedMetrics();
    }

    private String mapRoomTypeForPoints(String roomType) {
        switch (roomType.toUpperCase()) {
            case "S": case "NS": case "ANS": case "ABF": case "AKS":
                return "S";
            case "D": case "ND": case "AND":
                return "D";
            case "T": case "NT": case "ANT": case "ADT":
                return "T";
            case "FD": case "NFD":
                return "FD";
            default:
                return roomType;
        }
    }

    private boolean isTwinRoomType(String roomType) {
        return "T".equals(roomType) || "NT".equals(roomType) ||
                "ANT".equals(roomType) || "ADT".equals(roomType);
    }
    /**
     * 部屋詳細編集ダイアログ（部屋入れ替え機能付き）
     */
    private void showRoomDetailEditor(String staffName) {
        StaffData staffData = staffDataMap.get(staffName);
        if (staffData == null) return;

        JDialog dialog = new JDialog(this, displayName(staffName) + " - 部屋詳細編集", true);
        dialog.setLayout(new BorderLayout());

        JPanel mainPanel = new JPanel(new BorderLayout());
        mainPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel infoPanel = new JPanel(new GridLayout(2, 1));
        infoPanel.setBorder(BorderFactory.createTitledBorder("スタッフ情報"));
        infoPanel.add(new JLabel("スタッフ: " + displayName(staffName)));
        infoPanel.add(new JLabel("作業者タイプ: " + staffData.getWorkerTypeDisplay()));
        mainPanel.add(infoPanel, BorderLayout.NORTH);

        JPanel roomPanel = new JPanel(new BorderLayout());
        roomPanel.setBorder(BorderFactory.createTitledBorder("担当部屋"));

        DefaultListModel<RoomListItem> listModel = new DefaultListModel<>();

        if (!staffData.detailedRoomsByFloor.isEmpty()) {
            List<Integer> sortedFloors = new ArrayList<>(staffData.detailedRoomsByFloor.keySet());
            Collections.sort(sortedFloors);

            for (int floor : sortedFloors) {
                List<FileProcessor.Room> rooms = new ArrayList<>(staffData.detailedRoomsByFloor.get(floor));
                rooms.sort((r1, r2) -> {
                    try {
                        int num1 = r1.roomNumber.replaceAll("[^0-9]", "").isEmpty() ? 0 : Integer.parseInt(r1.roomNumber.replaceAll("[^0-9]", ""));
                        int num2 = r2.roomNumber.replaceAll("[^0-9]", "").isEmpty() ? 0 : Integer.parseInt(r2.roomNumber.replaceAll("[^0-9]", ""));
                        return Integer.compare(num1, num2); // 表示のみ昇順
                    } catch (NumberFormatException e) {
                        return r1.roomNumber.compareTo(r2.roomNumber);
                    }
                });
                for (FileProcessor.Room room : rooms) {
                    listModel.addElement(new RoomListItem(room, floor));
                }
            }
        }

        JList<RoomListItem> roomList = new JList<>(listModel);
        roomList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        roomList.setCellRenderer(new RoomListCellRenderer());

        JScrollPane scrollPane = new JScrollPane(roomList);
        scrollPane.setPreferredSize(new Dimension(400, 300));
        roomPanel.add(scrollPane, BorderLayout.CENTER);

        JPanel roomButtonPanel = new JPanel(new FlowLayout());

        JButton moveSelectedButton = new JButton("選択した部屋を移動");
        moveSelectedButton.addActionListener(e -> {
            List<RoomListItem> selected = roomList.getSelectedValuesList();
            if (!selected.isEmpty()) {
                moveSelectedRooms(staffName, selected, dialog);
            }
        });
        roomButtonPanel.add(moveSelectedButton);

        JButton swapRoomButton = new JButton("部屋交換");
        swapRoomButton.addActionListener(e -> {
            List<RoomListItem> selected = roomList.getSelectedValuesList();
            if (!selected.isEmpty()) {
                showRoomSwapDialog(staffName, selected, dialog);
            } else {
                JOptionPane.showMessageDialog(dialog,
                        "交換する部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
            }
        });
        roomButtonPanel.add(swapRoomButton);

        roomPanel.add(roomButtonPanel, BorderLayout.SOUTH);
        mainPanel.add(roomPanel, BorderLayout.CENTER);

        JButton closeButton = new JButton("閉じる");
        closeButton.addActionListener(e -> dialog.dispose());
        mainPanel.add(closeButton, BorderLayout.SOUTH);

        dialog.add(mainPanel);
        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    /**
     * 選択した部屋を他のスタッフに移動する
     */
    private void moveSelectedRooms(String fromStaff, List<RoomListItem> selectedRooms, JDialog parentDialog) {
        String[] staffNames = staffDataMap.keySet().stream()
                .filter(name -> !name.equals(fromStaff))
                .toArray(String[]::new);

        if (staffNames.length == 0) {
            JOptionPane.showMessageDialog(parentDialog, "移動先のスタッフがいません", "エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // ★スタッフ名変更: 選択肢は表示名で出し、選択結果を元の名前へ戻す（表示名は重複不可）
        Map<String, String> nameByDisplay = new LinkedHashMap<>();
        for (String name : staffNames) {
            nameByDisplay.put(displayName(name), name);
        }
        String[] displayNames = nameByDisplay.keySet().toArray(new String[0]);
        String targetStaff = nameByDisplay.get((String) JOptionPane.showInputDialog(
                parentDialog,
                "移動先のスタッフを選択してください:",
                "部屋移動",
                JOptionPane.QUESTION_MESSAGE,
                null,
                displayNames,
                displayNames[0]
        ));

        if (targetStaff != null) {
            moveRoomsToStaff(fromStaff, targetStaff, selectedRooms);
            parentDialog.dispose();
            statusLabel.setText(String.format("%d室を %s から %s に移動しました",
                    selectedRooms.size(), displayName(fromStaff), displayName(targetStaff)));
            refreshTable();
        }
    }

    /**
     * 部屋交換ダイアログを表示（複数選択対応）
     */
    private void showRoomSwapDialog(String staffName, List<RoomListItem> roomsToSwap, JDialog parentDialog) {

        // 他のスタッフの部屋リストを収集（本館→別館、階数昇順、部屋番号昇順）
        Map<RoomListItem, String> staffNameByItem = new LinkedHashMap<>();

        // 全候補を一旦リストに収集
        List<RoomListItem> candidateList = new ArrayList<>();
        for (Map.Entry<String, StaffData> entry : staffDataMap.entrySet()) {
            if (!entry.getKey().equals(staffName)) {
                String otherStaffName = entry.getKey();
                StaffData staff = entry.getValue();
                for (Map.Entry<Integer, List<FileProcessor.Room>> floorEntry : staff.detailedRoomsByFloor.entrySet()) {
                    int floor = floorEntry.getKey();
                    for (FileProcessor.Room room : floorEntry.getValue()) {
                        RoomListItem item = new RoomListItem(room, floor);
                        candidateList.add(item);
                        staffNameByItem.put(item, otherStaffName);
                    }
                }
            }
        }

        if (candidateList.isEmpty()) {
            JOptionPane.showMessageDialog(parentDialog, "交換できる部屋がありません", "エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // 本館(floor<=20)→別館(floor>20)、同一建物内は階数昇順、同一階は部屋番号昇順にソート
        candidateList.sort((a, b) -> {
            boolean aIsAnnex = a.floor > 20;
            boolean bIsAnnex = b.floor > 20;
            if (aIsAnnex != bIsAnnex) return Boolean.compare(aIsAnnex, bIsAnnex);
            if (a.floor != b.floor) return Integer.compare(a.floor, b.floor);
            try {
                String na = a.room.roomNumber.replaceAll("[^0-9]", "");
                String nb = b.room.roomNumber.replaceAll("[^0-9]", "");
                if (!na.isEmpty() && !nb.isEmpty()) return Integer.compare(Integer.parseInt(na), Integer.parseInt(nb));
            } catch (NumberFormatException ignored) {}
            return a.room.roomNumber.compareTo(b.room.roomNumber);
        });

        DefaultListModel<RoomListItem> swapCandidatesModel = new DefaultListModel<>();
        for (RoomListItem item : candidateList) {
            swapCandidatesModel.addElement(item);
        }

        JDialog swapDialog = new JDialog(parentDialog, "部屋交換", true);
        swapDialog.setLayout(new BorderLayout());

        // 交換元情報パネル
        JPanel infoPanel = new JPanel();
        infoPanel.setLayout(new BoxLayout(infoPanel, BoxLayout.Y_AXIS));
        infoPanel.setBorder(BorderFactory.createTitledBorder("交換する部屋（" + displayName(staffName) + "）"));
        for (RoomListItem item : roomsToSwap) {
            infoPanel.add(new JLabel("  " + item.toString()));
        }
        swapDialog.add(infoPanel, BorderLayout.NORTH);

        // 交換先リスト（複数選択可、担当者名も表示）
        JList<RoomListItem> candidateJList = new JList<>(swapCandidatesModel);
        candidateJList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        candidateJList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value,
                                                          int index, boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof RoomListItem) {
                    RoomListItem item = (RoomListItem) value;
                    String ownerName = displayName(staffNameByItem.getOrDefault(item, "不明"));
                    String typeDisplay = item.room.isEco ? detailedType(item.room) + "/エコ" : detailedType(item.room);
                    String floorName = item.floor <= 20 ? item.floor + "階" : "別館" + (item.floor - 20) + "階";
                    setText(item.room.roomNumber + " (" + typeDisplay + ") - " + floorName + " 【" + ownerName + "】");

                    if (item.room.isEco) {
                        setForeground(java.awt.Color.BLUE);
                    } else {
                        switch (item.room.roomType) {
                            case "T": case "NT": case "ANT": case "ADT":
                                setForeground(new java.awt.Color(204, 153, 0));
                                break;
                            case "FD":
                                setForeground(java.awt.Color.RED);
                                break;
                            default:
                                setForeground(java.awt.Color.BLACK);
                        }
                    }
                }
                return this;
            }
        });

        JScrollPane scrollPane = new JScrollPane(candidateJList);
        scrollPane.setPreferredSize(new Dimension(500, 300));
        scrollPane.setBorder(BorderFactory.createTitledBorder(
                "交換先の部屋を選択（" + roomsToSwap.size() + "部屋選択してください）"));
        swapDialog.add(scrollPane, BorderLayout.CENTER);

        JPanel buttonPanel = new JPanel(new FlowLayout());
        JButton executeButton = new JButton("交換実行");
        executeButton.addActionListener(e -> {
            List<RoomListItem> selectedCandidates = candidateJList.getSelectedValuesList();
            if (selectedCandidates.isEmpty()) {
                JOptionPane.showMessageDialog(swapDialog, "交換先の部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (selectedCandidates.size() != roomsToSwap.size()) {
                JOptionPane.showMessageDialog(swapDialog,
                        String.format("交換元: %d部屋、交換先: %d部屋 — 同じ数を選択してください",
                                roomsToSwap.size(), selectedCandidates.size()),
                        "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            // ペアごとに交換
            for (int i = 0; i < roomsToSwap.size(); i++) {
                RoomListItem fromItem = roomsToSwap.get(i);
                RoomListItem toItem = selectedCandidates.get(i);
                String targetStaff = staffNameByItem.get(toItem);
                if (targetStaff == null) targetStaff = findStaffForRoom(toItem.room);
                if (targetStaff != null) {
                    swapRoomsBetweenStaff(staffName, fromItem, targetStaff, toItem);
                }
            }

            swapDialog.dispose();
            parentDialog.dispose();

            if (roomsToSwap.size() == 1) {
                statusLabel.setText(String.format("部屋交換完了: %s ⇔ %s",
                        roomsToSwap.get(0).room.roomNumber, selectedCandidates.get(0).room.roomNumber));
            } else {
                statusLabel.setText(String.format("部屋交換完了: %d部屋を交換しました", roomsToSwap.size()));
            }
            refreshTable();
        });

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> swapDialog.dispose());

        buttonPanel.add(executeButton);
        buttonPanel.add(cancelButton);
        swapDialog.add(buttonPanel, BorderLayout.SOUTH);

        swapDialog.pack();
        swapDialog.setLocationRelativeTo(parentDialog);
        swapDialog.setVisible(true);
    }

    /**
     * 指定した部屋を担当しているスタッフを見つける
     */
    private String findStaffForRoom(FileProcessor.Room targetRoom) {
        for (Map.Entry<String, StaffData> entry : staffDataMap.entrySet()) {
            StaffData staff = entry.getValue();
            for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                for (FileProcessor.Room room : rooms) {
                    if (room.roomNumber.equals(targetRoom.roomNumber)) {
                        return entry.getKey();
                    }
                }
            }
        }
        return null;
    }

    /**
     * 部屋をスタッフ間で移動
     */
    private void moveRoomsToStaff(String fromStaff, String toStaff, List<RoomListItem> roomsToMove) {
        StaffData fromData = staffDataMap.get(fromStaff);
        StaffData toData = staffDataMap.get(toStaff);

        if (fromData == null || toData == null) return;

        // 移動する部屋を削除
        for (RoomListItem roomItem : roomsToMove) {
            removeRoomFromStaff(fromData, roomItem.room);
            addRoomToStaff(toData, roomItem.room, roomItem.floor);
        }

        // ポイント再計算
        recalculateStaffPoints(fromData);
        recalculateStaffPoints(toData);
    }

    /**
     * 2つのスタッフ間で部屋を交換
     */
    private void swapRoomsBetweenStaff(String staff1, RoomListItem room1, String staff2, RoomListItem room2) {
        StaffData data1 = staffDataMap.get(staff1);
        StaffData data2 = staffDataMap.get(staff2);

        if (data1 == null || data2 == null) return;

        // 部屋を削除
        removeRoomFromStaff(data1, room1.room);
        removeRoomFromStaff(data2, room2.room);

        // 部屋を追加（交換）
        addRoomToStaff(data1, room2.room, room2.floor);
        addRoomToStaff(data2, room1.room, room1.floor);

        // ポイント再計算
        recalculateStaffPoints(data1);
        recalculateStaffPoints(data2);
    }

    /**
     * スタッフから部屋を削除
     */
    private void removeRoomFromStaff(StaffData staff, FileProcessor.Room room) {
        for (Map.Entry<Integer, List<FileProcessor.Room>> entry : staff.detailedRoomsByFloor.entrySet()) {
            List<FileProcessor.Room> rooms = entry.getValue();
            rooms.removeIf(r -> r.roomNumber.equals(room.roomNumber));
        }

        // 空になったフロアを削除
        staff.detailedRoomsByFloor.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        staff.floors = new ArrayList<>(staff.detailedRoomsByFloor.keySet());
        Collections.sort(staff.floors);
    }

    /**
     * スタッフに部屋を追加
     */
    private void addRoomToStaff(StaffData staff, FileProcessor.Room room, int floor) {
        staff.detailedRoomsByFloor.computeIfAbsent(floor, k -> new ArrayList<>()).add(room);

        if (!staff.floors.contains(floor)) {
            staff.floors.add(floor);
            Collections.sort(staff.floors);
        }
    }

    /**
     * ★修正: テーブルデータ読み込み（新しい列に対応、グループ境界計算追加）
     */
    protected void loadAssignmentData() {
        tableModel.setRowCount(0);
        groupBoundaryRows.clear();

        List<StaffData> sortedStaff = getSortedStaffList();

        int previousGroupKey = -1;
        int rowIndex = 0;

        for (StaffData staff : sortedStaff) {
            // グループ境界の検出（大浴場清掃と制約優先度の組み合わせで判定）
            int currentGroupKey = calculateGroupKey(staff);
            if (previousGroupKey != -1 && currentGroupKey != previousGroupKey) {
                groupBoundaryRows.add(rowIndex);
            }
            previousGroupKey = currentGroupKey;

            Object[] row = {
                    staff.name,
                    staff.getWorkerTypeDisplay(),
                    staff.getLinenClosetDisplay(),             // リネン庫担当階
                    staff.normalSingleRoomCount,  // ★修正: 通常シングル数を表示
                    staff.twinRoomCount,
                    staff.ecoRoomCount,
                    String.format("%.1f", staff.convertedTotalRooms),
                    staff.getColoredDetailedRoomDisplay()  // ★ここが変更点
            };
            tableModel.addRow(row);
            rowIndex++;
        }

        // テーブルの再描画を要求
        assignmentTable.repaint();
    }

    /**
     * ★追加: グループキーを計算（大浴場清掃タイプと制約優先度の組み合わせ）
     */
    private int calculateGroupKey(StaffData staff) {
        // 大浴場清掃は別グループ（0-9）
        if (staff.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
            return 0; // 大浴場清掃グループ
        }
        // ★追加: 備品発注担当グループ（大浴場清掃の次）
        if (staff.isSuppliesOrder) {
            return 5;
        }
        // 通常スタッフは制約優先度でグループ分け（10以上）
        return 10 + getConstraintPriority(staff);
    }

    /**
     * ★修正: ソート済みスタッフリストを取得
     * 表示順序: 大浴場清掃 → 本館制限 → 本館 → 両方 → 別館制限 → 別館 → 業者制限
     */
    private List<StaffData> getSortedStaffList() {
        List<StaffData> sortedStaff = new ArrayList<>(staffDataMap.values());

        sortedStaff.sort((s1, s2) -> {
            // 1. 大浴場清掃が最優先
            if (s1.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE &&
                    s2.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                return -1;
            }
            if (s1.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE &&
                    s2.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                return 1;
            }

            // ★追加: 1.5 備品発注担当を大浴場清掃の次に並べる
            if (s1.isSuppliesOrder != s2.isSuppliesOrder) {
                return s1.isSuppliesOrder ? -1 : 1;
            }

            // 2. 制約タイプによる優先度
            int constraintPriority1 = getConstraintPriority(s1);
            int constraintPriority2 = getConstraintPriority(s2);

            if (constraintPriority1 != constraintPriority2) {
                return Integer.compare(constraintPriority1, constraintPriority2);
            }

            // 3. 建物分類による優先度
            int buildingPriority1 = getBuildingPriority(s1);
            int buildingPriority2 = getBuildingPriority(s2);

            if (buildingPriority1 != buildingPriority2) {
                return Integer.compare(buildingPriority1, buildingPriority2);
            }

            // 4. 同じ建物分類内では担当最小階数で比較
            int minFloor1 = getRepresentativeFloor(s1);
            int minFloor2 = getRepresentativeFloor(s2);

            if (minFloor1 != minFloor2) {
                return Integer.compare(minFloor1, minFloor2);
            }

            // 5. 階数も同じ場合はスタッフ名で比較（★修正: 入れ替え後も位置が変わらないようoriginalNameを使用）
            return s1.originalName.compareTo(s2.originalName);
        });

        return sortedStaff;
    }

    private int getConstraintPriority(StaffData staff) {
        boolean isRestricted = !"制限なし".equals(staff.constraintType);
        boolean isVendor = "業者制限".equals(staff.constraintType);

        // 業者制限は最後
        if (isVendor) {
            return 6;
        }

        // 建物による分類
        if (staff.hasMainBuilding && !staff.hasAnnexBuilding) {
            // 本館のみ
            return isRestricted ? 1 : 2;
        } else if (staff.hasMainBuilding && staff.hasAnnexBuilding) {
            // 両方
            return 3;
        } else if (!staff.hasMainBuilding && staff.hasAnnexBuilding) {
            // 別館のみ
            return isRestricted ? 4 : 5;
        }

        return 99; // その他
    }

    /**
     * @param staff スタッフデータ
     * @return 1:本館専任, 2:館跨ぎ, 3:別館専任
     */
    private int getBuildingPriority(StaffData staff) {
        if (staff.hasMainBuilding && !staff.hasAnnexBuilding) {
            return 1; // 本館専任
        } else if (staff.hasMainBuilding && staff.hasAnnexBuilding) {
            return 2; // 館跨ぎ
        } else if (!staff.hasMainBuilding && staff.hasAnnexBuilding) {
            return 3; // 別館専任
        } else {
            return 4; // 未分類（通常は発生しない）
        }
    }

    /**
     * ★変更不要: 代表階数を取得（ソート用）
     *
     * @param staff スタッフデータ
     * @return ソート用の代表階数
     */
    private int getRepresentativeFloor(StaffData staff) {
        if (staff.floors.isEmpty()) {
            return Integer.MAX_VALUE;
        }

        int buildingPriority = getBuildingPriority(staff);

        switch (buildingPriority) {
            case 1: // 本館専任
                return getMinFloorInRange(staff.floors, 1, 10);

            case 3: // 別館専任
                return getMinFloorInRange(staff.floors, 11, Integer.MAX_VALUE);

            case 2: // 館跨ぎ
                // 館跨ぎの場合は本館の最小階を優先
                int mainMin = getMinFloorInRange(staff.floors, 1, 10);
                if (mainMin != Integer.MAX_VALUE) {
                    return mainMin;
                }
                return getMinFloorInRange(staff.floors, 11, Integer.MAX_VALUE);

            default:
                return staff.floors.stream().mapToInt(Integer::intValue).min().orElse(Integer.MAX_VALUE);
        }
    }

    /**
     * ★変更不要: 指定範囲内の最小階数を取得
     */
    private int getMinFloorInRange(List<Integer> floors, int minRange, int maxRange) {
        OptionalInt result = floors.stream()
                .filter(floor -> floor >= minRange && floor <= maxRange)
                .mapToInt(Integer::intValue)
                .min();

        return result.orElse(Integer.MAX_VALUE);
    }

    // ★変更不要：既存のまま
    private void refreshTable() {
        loadAssignmentData();  // 修正済みのloadAssignmentDataが呼ばれる

        remove(summaryPanel);
        summaryPanel = createSummaryPanel();
        add(summaryPanel, BorderLayout.NORTH);
        revalidate();
        repaint();
    }

    // ★削除: 「Excel出力」機能（exportToExcel / createCleaningExcelFile）は
    //   「指示書出力」（exportToInstructionTemplate）に一本化したため削除。
    //   「本日清掃」データの書き込み本体は writeCleaningSheetData として存続している。

    /**
     * ★新規: 「本日清掃」データをシートへ書き込む共通処理。
     * 従来の「Excel出力」機能（createCleaningExcelFile・削除済み）の本体をそのまま抽出したもので、出力内容は従来と同一。
     * @param workbook 書き込み先ワークブック（新規ブック／原本コピーの両方に対応）
     * @param sheet 書き込み先シート
     * @param adjustColumnWidths 列幅調整を行うか（新規ブック=true、原本コピー=false: 原本の列幅を維持）
     */
    private void writeCleaningSheetData(XSSFWorkbook workbook, Sheet sheet, boolean adjustColumnWidths) {

        // ソート済みスタッフリストを取得
        List<StaffData> sortedStaff = getSortedStaffList();

        // エコ列スタイル（水色）
        XSSFCellStyle ecoStyle = workbook.createCellStyle();
        ecoStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte)173, (byte)216, (byte)230}, null));
        ecoStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        ecoStyle.setAlignment(HorizontalAlignment.CENTER);

        // 通常清掃列スタイル（薄緑）
        XSSFCellStyle normalStyle = workbook.createCellStyle();
        normalStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte)198, (byte)239, (byte)206}, null));
        normalStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        normalStyle.setAlignment(HorizontalAlignment.CENTER);

        int currentRow = 0;  // 現在の行（0始まり）

        for (StaffData staff : sortedStaff) {
            // 担当者が変わる場合、次のセット境界に移動
            if (!isAtSetBoundary(currentRow)) {
                currentRow = getNextSetBoundary(currentRow);
            }

            // 部屋を通常清掃とEcoに分類
            List<FileProcessor.Room> normalRooms = new ArrayList<>();
            List<FileProcessor.Room> ecoRooms = new ArrayList<>();

            if (staff.detailedRoomsByFloor != null) {
                for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                    for (FileProcessor.Room room : rooms) {
                        if (room.isEcoClean) {
                            ecoRooms.add(room);
                        } else {
                            normalRooms.add(room);
                        }
                    }
                }
            }

            // 部屋番号順にソート
            normalRooms.sort(Comparator.comparing(r -> r.roomNumber));
            ecoRooms.sort(Comparator.comparing(r -> r.roomNumber));

            // スタッフの最初の行を記録（リネン担当階を書き込むため）
            int staffFirstRow = currentRow;

            // 通常清掃部屋を出力
            for (FileProcessor.Room room : normalRooms) {
                Row row = sheet.createRow(currentRow);
                writeRoomData(row, displayName(staff.name), room);
                currentRow++;
            }

            // Eco部屋がある場合、1行空けて出力
            if (!ecoRooms.isEmpty()) {
                if (!normalRooms.isEmpty()) {
                    currentRow++;  // 空行
                }
                for (FileProcessor.Room room : ecoRooms) {
                    Row row = sheet.createRow(currentRow);
                    writeRoomData(row, displayName(staff.name), room);
                    currentRow++;
                }
            }

            // E列: リネン担当階（スタッフの最初の行に出力）
            if (staff.isLinenClosetCleaning && staff.linenClosetFloors != null
                    && !staff.linenClosetFloors.isEmpty()) {
                Row firstRow = sheet.getRow(staffFirstRow);
                if (firstRow != null) {
                    Cell cellLinen = firstRow.createCell(4);
                    // 階番号をソートして "2,8F" 形式で出力
                    List<Integer> sortedFloors = new ArrayList<>(staff.linenClosetFloors);
                    Collections.sort(sortedFloors);
                    StringBuilder floorSb = new StringBuilder();
                    for (int i = 0; i < sortedFloors.size(); i++) {
                        if (i > 0) floorSb.append(",");
                        int f = sortedFloors.get(i);
                        if (f > 20) {
                            floorSb.append("別").append(f - 20);
                        } else {
                            floorSb.append(f);
                        }
                    }
                    floorSb.append("F");
                    cellLinen.setCellValue(floorSb.toString());
                }
            }

            // スタッフ最初の行を取得（集計出力用）
            Row firstRow = sheet.getRow(staffFirstRow);
            if (firstRow == null) firstRow = sheet.createRow(staffFirstRow);

            // F〜I列: エコ部屋タイプ別カウント（水色）
            {
                int ecoS = 0, ecoT = 0, ecoD = 0, ecoFD = 0;
                for (FileProcessor.Room room : ecoRooms) {
                    switch (room.roomType) {
                        case "S": case "NS": case "ANS": case "ABF": case "AKS": ecoS++; break;
                        case "T": case "NT": case "ANT": case "ADT": ecoT++; break;
                        case "D": case "ND": case "AND": ecoD++; break;
                        case "FD": ecoFD++; break;
                    }
                }
                if (ecoS > 0)  { Cell c = firstRow.createCell(5); c.setCellValue(ecoS);  c.setCellStyle(ecoStyle); }
                if (ecoT > 0)  { Cell c = firstRow.createCell(6); c.setCellValue(ecoT);  c.setCellStyle(ecoStyle); }
                if (ecoD > 0)  { Cell c = firstRow.createCell(7); c.setCellValue(ecoD);  c.setCellStyle(ecoStyle); }
                if (ecoFD > 0) { Cell c = firstRow.createCell(8); c.setCellValue(ecoFD); c.setCellStyle(ecoStyle); }
            }

            // J〜M列: 通常清掃部屋タイプ別カウント（薄緑）
            {
                int normS = 0, normT = 0, normD = 0, normFD = 0;
                for (FileProcessor.Room room : normalRooms) {
                    switch (room.roomType) {
                        case "S": case "NS": case "ANS": case "ABF": case "AKS": normS++; break;
                        case "T": case "NT": case "ANT": case "ADT": normT++; break;
                        case "D": case "ND": case "AND": normD++; break;
                        case "FD": normFD++; break;
                    }
                }
                if (normS > 0)  { Cell c = firstRow.createCell(9);  c.setCellValue(normS);  c.setCellStyle(normalStyle); }
                if (normT > 0)  { Cell c = firstRow.createCell(10); c.setCellValue(normT);  c.setCellStyle(normalStyle); }
                if (normD > 0)  { Cell c = firstRow.createCell(11); c.setCellValue(normD);  c.setCellStyle(normalStyle); }
                if (normFD > 0) { Cell c = firstRow.createCell(12); c.setCellValue(normFD); c.setCellStyle(normalStyle); }
            }
        }

        // ★新規: 残し部屋ブロックの出力（全スタッフの後・最終セット）
        // 対象: 残し部屋設定(excludedRooms) + 未割り当て発(unassignedExcludedRooms) の両方
        Set<String> allExcludedRoomNumbers = new HashSet<>(excludedRooms);
        allExcludedRoomNumbers.addAll(unassignedExcludedRooms);

        if (!allExcludedRoomNumbers.isEmpty() && processingResult.cleaningDataObj != null) {
            // Roomオブジェクトを収集（roomsToCleanから参照）し、通常清掃とEcoに分類
            // ★残し部屋(事前設定): 事前除外部屋はroomsToCleanに含まれないため、検索対象に追加する
            List<FileProcessor.Room> excludedSearchPool =
                    new ArrayList<>(processingResult.cleaningDataObj.roomsToClean);
            if (processingResult.cleaningDataObj.preExcludedRooms != null) {
                excludedSearchPool.addAll(processingResult.cleaningDataObj.preExcludedRooms);
            }

            List<FileProcessor.Room> excludedNormalRooms = new ArrayList<>();
            List<FileProcessor.Room> excludedEcoRooms = new ArrayList<>();

            for (FileProcessor.Room room : excludedSearchPool) {
                if (allExcludedRoomNumbers.contains(room.roomNumber)) {
                    if (room.isEcoClean) {
                        excludedEcoRooms.add(room);
                    } else {
                        excludedNormalRooms.add(room);
                    }
                }
            }

            if (!excludedNormalRooms.isEmpty() || !excludedEcoRooms.isEmpty()) {
                // 次のセット境界に移動（スタッフ出力と同じ規則）
                if (!isAtSetBoundary(currentRow)) {
                    currentRow = getNextSetBoundary(currentRow);
                }

                // 部屋番号順にソート
                excludedNormalRooms.sort(Comparator.comparing(r -> r.roomNumber));
                excludedEcoRooms.sort(Comparator.comparing(r -> r.roomNumber));

                // ブロックの最初の行を記録（集計出力用）
                int excludedFirstRow = currentRow;

                // 通常清掃部屋を出力（A列の担当名は「残し部屋」）
                for (FileProcessor.Room room : excludedNormalRooms) {
                    Row row = sheet.createRow(currentRow);
                    writeRoomData(row, "残し部屋", room);
                    currentRow++;
                }

                // Eco部屋がある場合、1行空けて出力（スタッフ出力と同形式）
                if (!excludedEcoRooms.isEmpty()) {
                    if (!excludedNormalRooms.isEmpty()) {
                        currentRow++;  // 空行
                    }
                    for (FileProcessor.Room room : excludedEcoRooms) {
                        Row row = sheet.createRow(currentRow);
                        writeRoomData(row, "残し部屋", room);
                        currentRow++;
                    }
                }

                // ブロック最初の行を取得（集計出力用）
                Row excludedHeadRow = sheet.getRow(excludedFirstRow);
                if (excludedHeadRow == null) excludedHeadRow = sheet.createRow(excludedFirstRow);

                // F〜I列: エコ部屋タイプ別カウント（水色）
                {
                    int ecoS = 0, ecoT = 0, ecoD = 0, ecoFD = 0;
                    for (FileProcessor.Room room : excludedEcoRooms) {
                        switch (room.roomType) {
                            case "S": case "NS": case "ANS": case "ABF": case "AKS": ecoS++; break;
                            case "T": case "NT": case "ANT": case "ADT": ecoT++; break;
                            case "D": case "ND": case "AND": ecoD++; break;
                            case "FD": ecoFD++; break;
                        }
                    }
                    if (ecoS > 0)  { Cell c = excludedHeadRow.createCell(5); c.setCellValue(ecoS);  c.setCellStyle(ecoStyle); }
                    if (ecoT > 0)  { Cell c = excludedHeadRow.createCell(6); c.setCellValue(ecoT);  c.setCellStyle(ecoStyle); }
                    if (ecoD > 0)  { Cell c = excludedHeadRow.createCell(7); c.setCellValue(ecoD);  c.setCellStyle(ecoStyle); }
                    if (ecoFD > 0) { Cell c = excludedHeadRow.createCell(8); c.setCellValue(ecoFD); c.setCellStyle(ecoStyle); }
                }

                // J〜M列: 通常清掃部屋タイプ別カウント（薄緑）
                {
                    int normS = 0, normT = 0, normD = 0, normFD = 0;
                    for (FileProcessor.Room room : excludedNormalRooms) {
                        switch (room.roomType) {
                            case "S": case "NS": case "ANS": case "ABF": case "AKS": normS++; break;
                            case "T": case "NT": case "ANT": case "ADT": normT++; break;
                            case "D": case "ND": case "AND": normD++; break;
                            case "FD": normFD++; break;
                        }
                    }
                    if (normS > 0)  { Cell c = excludedHeadRow.createCell(9);  c.setCellValue(normS);  c.setCellStyle(normalStyle); }
                    if (normT > 0)  { Cell c = excludedHeadRow.createCell(10); c.setCellValue(normT);  c.setCellStyle(normalStyle); }
                    if (normD > 0)  { Cell c = excludedHeadRow.createCell(11); c.setCellValue(normD);  c.setCellStyle(normalStyle); }
                    if (normFD > 0) { Cell c = excludedHeadRow.createCell(12); c.setCellValue(normFD); c.setCellStyle(normalStyle); }
                }
            }
        }

        // 列幅を調整（新規ブック作成時のみ。原本コピーでは原本の列幅を維持）
        if (adjustColumnWidths) {
            sheet.setColumnWidth(0, 12 * 256);  // A: 担当
            sheet.setColumnWidth(1, 8 * 256);   // B: 部屋番号
            sheet.setColumnWidth(2, 6 * 256);   // C: 連泊
            sheet.setColumnWidth(3, 12 * 256);  // D: エコ清掃/エコドア入室禁止
            sheet.setColumnWidth(4, 10 * 256);  // E: リネン担当階
            sheet.setColumnWidth(5, 5 * 256);   // F: エコS
            sheet.setColumnWidth(6, 5 * 256);   // G: エコT
            sheet.setColumnWidth(7, 5 * 256);   // H: エコD
            sheet.setColumnWidth(8, 5 * 256);   // I: エコFD
            sheet.setColumnWidth(9, 5 * 256);   // J: 通S
            sheet.setColumnWidth(10, 5 * 256);  // K: 通T
            sheet.setColumnWidth(11, 5 * 256);  // L: 通D
            sheet.setColumnWidth(12, 5 * 256);  // M: 通FD
        }
    }

    /**
     * ★新規: 清掃指示書（原本）のコピーへ「本日清掃」タブを出力する。
     * ・原本ファイルは自動検出（見つからない場合のみ手動選択にフォールバック）
     * ・原本自体は変更せず、「清掃指示書_yyyyMMdd.xlsm」として原本と同じフォルダに出力
     */
    private void exportToInstructionTemplate() {
        // 1) 原本テンプレートを自動検出
        java.io.File templateFile = findInstructionTemplateFile();

        // 見つからない場合は手動選択にフォールバック
        if (templateFile == null) {
            JOptionPane.showMessageDialog(this,
                    "原本指示書作成システム（ファイル名に「指示書作成システム」を含む .xlsm）が\n" +
                            "見つかりませんでした。ファイルを手動で選択してください。\n\n" +
                            "※選択したファイルの場所は記憶され、次回からは自動で使用されます。",
                    "原本の選択", JOptionPane.INFORMATION_MESSAGE);

            JFileChooser fileChooser = new JFileChooser();
            fileChooser.setDialogTitle("原本指示書作成システム（.xlsm）を選択");
            fileChooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                    "Excelマクロ有効ブック (*.xlsm)", "xlsm"));
            fileChooser.setAcceptAllFileFilterUsed(false);
            if (fileChooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
                return;
            }
            templateFile = fileChooser.getSelectedFile();
        }

        // 確定した原本パスを記憶（次回以降はダイアログなしで自動使用）
        AppSettings.getInstance().setPath(
                AppSettings.KEY_INSTRUCTION_TEMPLATE, templateFile.getAbsolutePath());

        try {
            // 2) 日付付き出力ファイル名を生成（既存のExcel出力と同じ日付ロジック）
            String dateStr;
            if (processingResult.optimizationResult != null &&
                    processingResult.optimizationResult.targetDate != null) {
                dateStr = processingResult.optimizationResult.targetDate
                        .format(DateTimeFormatter.ofPattern("yyyyMMdd"));
            } else {
                dateStr = java.time.LocalDate.now()
                        .format(DateTimeFormatter.ofPattern("yyyyMMdd"));
            }

            String fileName = "清掃指示書_" + dateStr + ".xlsm";
            String filePath = templateFile.getParent() + java.io.File.separator + fileName;

            // 3) ファイルが既に存在する場合は確認
            java.io.File outputFile = new java.io.File(filePath);
            if (outputFile.exists()) {
                int result = JOptionPane.showConfirmDialog(this,
                        "ファイルが既に存在します。上書きしますか？\n" + fileName,
                        "確認", JOptionPane.YES_NO_OPTION);
                if (result != JOptionPane.YES_OPTION) {
                    return;
                }
            }

            // 4) 原本を読み込み→「本日清掃」タブへ書き込み→コピーとして保存（原本は変更しない）
            createInstructionExcelFromTemplate(templateFile, filePath);
            statusLabel.setText("清掃指示書を作成しました: " + filePath);

            JOptionPane.showMessageDialog(this,
                    "清掃指示書を作成しました:\n" + filePath +
                            "\n\n※原本ファイルは変更していません。",
                    "出力完了", JOptionPane.INFORMATION_MESSAGE);

        } catch (IOException e) {
            JOptionPane.showMessageDialog(this,
                    "ファイル出力中にエラーが発生しました: " + e.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * ★変更: 原本指示書作成システム（.xlsm）を探す。
     * 旧「清掃指示書（原本）.xlsm」から原本指示書作成システムへの移行に伴い、
     * ファイル名に「指示書作成システム」を含む .xlsm を対象とする。
     * 探索順:
     *   1) 前回選択して記憶されたパス（新原本の名前に一致する場合のみ採用。
     *      旧原本のパスが記憶されていても無視する）
     *   2) デスクトップ／ドキュメント／作業フォルダーを走査して名前で探す
     *      （複数見つかった場合は更新日時が最も新しいもの）
     * 見つからなければ null を返す（呼び出し元で手動選択にフォールバックする）。
     * @return 見つかったファイル。見つからなければ null
     */
    private java.io.File findInstructionTemplateFile() {
        // 1) 前回記憶されたパスを最優先で確認（新原本の名前のときだけ）
        java.io.File saved = AppSettings.getInstance()
                .getExistingFile(AppSettings.KEY_INSTRUCTION_TEMPLATE);
        if (isInstructionSystemFile(saved)) {
            return saved;
        }

        // 2) よく使うフォルダを走査して名前で探す（補助的な探索）
        String userHome = System.getProperty("user.home");
        String[] searchDirs = {
                userHome + java.io.File.separator + "Desktop",
                userHome + java.io.File.separator + "Documents",
                System.getProperty("user.dir")
        };
        java.io.File best = null;
        for (String dirPath : searchDirs) {
            java.io.File[] files = new java.io.File(dirPath).listFiles();
            if (files == null) {
                continue;
            }
            for (java.io.File cand : files) {
                if (isInstructionSystemFile(cand)
                        && (best == null || cand.lastModified() > best.lastModified())) {
                    best = cand;
                }
            }
        }
        return best;
    }

    /**
     * ★新規: 原本指示書作成システムのファイルかを判定する。
     * ファイル名に「指示書作成システム」を含む .xlsm（Excelの一時ファイル ~$ は除外）。
     */
    private boolean isInstructionSystemFile(java.io.File f) {
        if (f == null || !f.isFile()) {
            return false;
        }
        String name = f.getName();
        return name.endsWith(".xlsm")
                && name.contains("指示書作成システム")
                && !name.startsWith("~$");
    }

    /**
     * ★変更: 原本指示書作成システム（.xlsm）を読み込み、「指示書作成シート」の
     * 担当ブロックへ部屋割りを書き込んで別ファイル（コピー）として保存する。
     * 原本自体・数式・マクロには触れない。
     * ★★: コピー側の本館【原本】・別館【原本】（キー受け渡し書）のA列へ
     * 担当者名を自動記入する（B列ラベル・他の列・結合セル・列幅は変更しない）。
     */
    private void createInstructionExcelFromTemplate(java.io.File templateFile, String outputPath) throws IOException {
        final String SHEET_NAME = "指示書作成シート";

        try (FileInputStream fis = new FileInputStream(templateFile);
             XSSFWorkbook workbook = new XSSFWorkbook(fis)) {

            Sheet sheet = workbook.getSheet(SHEET_NAME);
            if (sheet == null) {
                throw new IOException("原本に「" + SHEET_NAME + "」シートが見つかりません: "
                        + templateFile.getName()
                        + "\n原本指示書作成システムの .xlsm を選択してください。");
            }

            // 指示書作成シートの担当ブロックへ書き込み
            // （原本のコピーに書くため既存データのクリアは不要。
            //   清掃時間などの数式・マクロには触れない）
            writeInstructionCreationSheet(sheet);

            // 本館【原本】・別館【原本】（キー受け渡し書）のA列へ担当者名を書き込み
            //   万一失敗しても、清掃指示書出力（担当ブロック＋保存）は必ず継続する
            try {
                writeKeyHandoverSheets(workbook);
            } catch (Exception e) {
                System.err.println("キー受け渡し書への担当者名書き込みに失敗しました: " + e.getMessage());
            }

            // 指示書タブのインスペクション／TV点検の数式をエコ部屋限定に修正
            //   万一失敗しても、清掃指示書出力（担当ブロック＋保存）は必ず継続する
            try {
                fixInspectionFormulas(workbook);
            } catch (Exception e) {
                System.err.println("インスペクション数式の修正に失敗しました: " + e.getMessage());
            }

            // 指示書タブの清掃報告用タイプの数式を、別館の簡略表記（T・DT）にも対応させる
            //   万一失敗しても、清掃指示書出力（担当ブロック＋保存）は必ず継続する
            try {
                fixReportTypeFormulas(workbook);
            } catch (Exception e) {
                System.err.println("清掃報告用タイプ数式の修正に失敗しました: " + e.getMessage());
            }

            // 指示書タブの担当リネン庫・大浴場清掃などの欄が、記入なしのときに「0」と表示されないようにする
            //   万一失敗しても、清掃指示書出力（担当ブロック＋保存）は必ず継続する
            try {
                fixBlankZeroFormulas(workbook);
            } catch (Exception e) {
                System.err.println("空欄時の0表示を防ぐ数式修正に失敗しました: " + e.getMessage());
            }

            // 開いたときに清掃時間・集計などの数式を再計算させる
            workbook.setForceFormulaRecalculation(true);

            // コピーとして保存（.xlsmのまま保存することでマクロも保持される）
            try (FileOutputStream fos = new FileOutputStream(outputPath)) {
                workbook.write(fos);
            }
        }
    }

    /**
     * ★新規: 原本指示書作成システムの「指示書作成シート」へ担当割りを書き込む。
     *
     * レイアウト（検証済み・全50ブロック）:
     *   ・1段 = 26行（見出し行・担当者名行・部屋18行・フッター6行）×10段
     *   ・1段に5ブロック（先頭列 M/U/AC/AK/AS、8列間隔）
     *   ・書き込むのは各ブロックの6列（部屋番号・タイプ・連泊・エコ・デュベ・備考）
     *     ＋担当者名＋担当リネン庫のみ。清掃時間列（S/AA/AI/AQ/AY）は原本の
     *     数式に任せる（エコ欄に値が入るとエコ清掃時間、空欄ならタイプ別時間）。
     *   ・タイプは本館は正式表記（NS/ZS/ZT…）のまま、別館のみ簡略表記
     *     （ANS→S / AND→D / ANT→T / ADT→DT）で書く。マスタの清掃時間検索は
     *     正式タイプをキーにしているため、簡略表記にした行は清掃時間の数式を
     *     正式タイプで検索する形に書き換える
     */
    private void writeInstructionCreationSheet(Sheet sheet) {
        // 清掃実施日（C2）を対象日で更新
        java.time.LocalDate targetDate = java.time.LocalDate.now();
        if (processingResult.optimizationResult != null &&
                processingResult.optimizationResult.targetDate != null) {
            targetDate = processingResult.optimizationResult.targetDate;
        }
        getCellForWrite(sheet, 1, 2).setCellValue(targetDate);

        int blockIndex = 0;
        for (StaffData staff : getSortedStaffList()) {
            // 部屋を通常清掃とエコに分類（従来の本日清掃出力と同じ分け方）
            List<FileProcessor.Room> normalRooms = new ArrayList<>();
            List<FileProcessor.Room> ecoRooms = new ArrayList<>();
            if (staff.detailedRoomsByFloor != null) {
                for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                    for (FileProcessor.Room room : rooms) {
                        (room.isEcoClean ? ecoRooms : normalRooms).add(room);
                    }
                }
            }
            blockIndex = writeInstructionBlocks(sheet, blockIndex, displayName(staff.name), staff,
                    normalRooms, ecoRooms);
            if (blockIndex < 0) {
                return;
            }
        }

        // 残し部屋ブロック（全スタッフの後）。担当者名は「残し部屋（本館）」「残し部屋（別館）」。
        // 対象: 残し部屋設定(excludedRooms) + 未割り当て発(unassignedExcludedRooms)
        //       （メイン画面で事前設定した残し部屋も unassignedExcludedRooms に含まれる）
        Set<String> allExcludedRoomNumbers = new HashSet<>(excludedRooms);
        allExcludedRoomNumbers.addAll(unassignedExcludedRooms);
        if (!allExcludedRoomNumbers.isEmpty() && processingResult.cleaningDataObj != null) {
            // 事前設定の残し部屋は roomsToClean に含まれないため、検索対象に追加する
            List<FileProcessor.Room> searchPool =
                    new ArrayList<>(processingResult.cleaningDataObj.roomsToClean);
            if (processingResult.cleaningDataObj.preExcludedRooms != null) {
                searchPool.addAll(processingResult.cleaningDataObj.preExcludedRooms);
            }
            // 建物ごとにブロックを分ける（本館 → 別館の順。部屋が無い建物はブロックを作らない）
            Set<String> added = new HashSet<>();
            for (String building : new String[]{"本館", "別館"}) {
                List<FileProcessor.Room> normalRooms = new ArrayList<>();
                List<FileProcessor.Room> ecoRooms = new ArrayList<>();
                for (FileProcessor.Room room : searchPool) {
                    boolean isAnnex = "別館".equals(room.building);
                    if (isAnnex != "別館".equals(building)) {
                        continue;
                    }
                    if (allExcludedRoomNumbers.contains(room.roomNumber) && added.add(room.roomNumber)) {
                        (room.isEcoClean ? ecoRooms : normalRooms).add(room);
                    }
                }
                if (!normalRooms.isEmpty() || !ecoRooms.isEmpty()) {
                    blockIndex = writeInstructionBlocks(sheet, blockIndex,
                            "残し部屋（" + building + "）", null, normalRooms, ecoRooms);
                    if (blockIndex < 0) {
                        return;
                    }
                }
            }
        }
    }

    /**
     * ★新規: 指示書作成シートへ1担当分（スタッフ1人、または残し部屋）のブロックを書き込む。
     * 通常（番号順）→ 1行空き → エコ（番号順）の順に並べ、18部屋を超える場合は
     * 次のブロックへ「（続き）」として書く。
     *
     * @param blockIndex 書き込み開始ブロック（0始まり）
     * @param name       担当者名欄に書く名前
     * @param staff      リネン庫・大浴場欄の記入に使うスタッフ。残し部屋ブロックは null（記入しない）
     * @return 次に使うブロック番号。ブロック数（50）を超えて書き込めなかった場合は -1
     */
    private int writeInstructionBlocks(Sheet sheet, int blockIndex, String name, StaffData staff,
                                       List<FileProcessor.Room> normalRooms,
                                       List<FileProcessor.Room> ecoRooms) {
        final int BAND_FIRST_ROW = 7;    // 0始まり: 1段目の見出し行（=8行目）
        final int BAND_HEIGHT = 26;      // 段の高さ（行数）
        final int BLOCK_FIRST_COL = 12;  // 0始まり: 1ブロック目の先頭列（=M列）
        final int BLOCK_WIDTH = 8;       // ブロックの幅（列数）
        final int BLOCKS_PER_BAND = 5;   // 1段あたりのブロック数
        final int ROOMS_PER_BLOCK = 18;  // 1ブロックに書ける部屋数
        final int TOTAL_BLOCKS = 50;     // 原本のブロック総数（10段×5）

        normalRooms.sort(Comparator.comparing(r -> r.roomNumber));
        ecoRooms.sort(Comparator.comparing(r -> r.roomNumber));

        // 通常（番号順）→ 1行空き → エコ（番号順）。18行に収まらない場合は空きなし
        List<FileProcessor.Room> ordered = new ArrayList<>(normalRooms);
        boolean withSeparator = !normalRooms.isEmpty() && !ecoRooms.isEmpty()
                && normalRooms.size() + ecoRooms.size() + 1 <= ROOMS_PER_BLOCK;
        if (withSeparator) {
            ordered.add(null);   // null = 空き行
        }
        ordered.addAll(ecoRooms);

        // 18部屋を超える場合は次のブロックへ「（続き）」として書く
        int offset = 0;
        boolean firstBlock = true;
        while (firstBlock || offset < ordered.size()) {
            if (blockIndex >= TOTAL_BLOCKS) {
                System.err.println("指示書作成シートのブロック数（50）を超えたため、"
                        + name + " 以降は書き込めませんでした。");
                return -1;
            }
            int bandTop = BAND_FIRST_ROW + (blockIndex / BLOCKS_PER_BAND) * BAND_HEIGHT;
            int col = BLOCK_FIRST_COL + (blockIndex % BLOCKS_PER_BAND) * BLOCK_WIDTH;

            // 担当者名（「清掃担当者：」ラベル右隣の結合セル左上。1段目なら N9 相当）
            String label = firstBlock ? name : name + "（続き）";
            getCellForWrite(sheet, bandTop + 1, col + 1).setCellValue(label);

            // 担当リネン庫（フッターのラベル右隣。1段目ブロック1なら S30 相当）
            if (firstBlock && staff != null) {
                String linen = formatLinenFloors(staff);
                if (!linen.isEmpty()) {
                    getCellForWrite(sheet, bandTop + 22, col + 6).setCellValue(linen);
                    // ドンディス確認拭き上げ補充担当（1段目ブロック1なら N28 相当）
                    //   リネン庫担当と同じ内容を記入する
                    getCellForWrite(sheet, bandTop + 20, col + 1).setCellValue(linen);
                }

                // 大浴場清掃ラベルの右隣（1段目ブロック1なら N29 相当）
                //   大浴場担当スタッフに限り、他の大浴場担当スタッフの担当フロア一覧を記入する
                String bathNote = formatOtherStaffFloorsForBath(staff);
                if (!bathNote.isEmpty()) {
                    getCellForWrite(sheet, bandTop + 21, col + 1).setCellValue(bathNote);
                }
            }

            // 部屋行（見出し行+2 から18行分）
            int wrote = 0;
            while (offset < ordered.size() && wrote < ROOMS_PER_BLOCK) {
                writeInstructionRoomRow(sheet, bandTop + 2 + wrote, col, ordered.get(offset));
                offset++;
                wrote++;
            }

            blockIndex++;
            firstBlock = false;
        }
        return blockIndex;
    }

    /**
     * ★新規: 指示書作成シートの1部屋分（ブロック先頭からの6セル）を書き込む。
     * 原本のVLOOKUP数式を消して値にするため、6セルとも明示的に上書きする。
     * room = null は通常清掃とエコの間の空き行。
     */
    private void writeInstructionRoomRow(Sheet sheet, int row, int col, FileProcessor.Room room) {
        for (int i = 0; i < 6; i++) {
            getCellForWrite(sheet, row, col + i).setBlank();
        }
        if (room == null) {
            return;
        }

        // 部屋番号（数値にできる場合は数値で）
        Cell roomCell = getCellForWrite(sheet, row, col);
        try {
            roomCell.setCellValue(Integer.parseInt(room.roomNumber));
        } catch (NumberFormatException e) {
            roomCell.setCellValue(room.roomNumber);
        }

        // タイプ（NS/ZS/ZT等の正式表記。清掃時間の数式がこの値をマスタから検索する。
        // room.roomType は割り当て計算用にS/D/T/FDへ丸められているため、
        // CSVの正式タイプを保持した rawRoomType を優先して使う）
        String typeText = (room.rawRoomType != null && !room.rawRoomType.isEmpty())
                ? room.rawRoomType : room.roomType;
        if (typeText != null && !typeText.isEmpty()) {
            // 別館は指示書上の表記を簡略化する（ANS→S / AND→D / ANT→T / ADT→DT。ABFはそのまま）
            String displayType = toInstructionDisplayType(typeText);
            getCellForWrite(sheet, row, col + 1).setCellValue(displayType);

            // 表記を変えた部屋は、清掃時間の数式（ブロック7列目）が表示タイプではなく
            // 正式タイプでマスタを検索するように書き換える。
            // （T・DT はマスタの「部屋タイプ表示」に無く、S・D は本館の行に当たってしまうため）
            if (!displayType.equals(typeText)) {
                String ecoRef = org.apache.poi.ss.util.CellReference.convertNumToColString(col + 3)
                        + (row + 1);
                getCellForWrite(sheet, row, col + 6).setCellFormula(
                        "IF(" + ecoRef + "<>\"\",マスタ!$H$8,IFERROR(VLOOKUP(\""
                                + typeText + "\",マスタ!$D$8:$E$87,2,FALSE),\"\"))");
            }
        }

        boolean isStay = "3".equals(room.roomStatus);

        // 連泊 = ○
        if (isStay) {
            getCellForWrite(sheet, row, col + 2).setCellValue("○");
        }

        // エコ = 「エコ」（値が入ると清掃時間の数式がエコ清掃時間を選ぶ）
        if (room.isEcoClean) {
            getCellForWrite(sheet, row, col + 3).setCellValue("エコ");
        }

        // デュベ列 = ●（エコDB上で対象日に「〇」＝3日周期の清掃日の部屋のみ。
        // 通常清掃・エコプランに関係なく〇の日だけ付け、
        // 空白（レコード無し）の日には付けない）
        if (isStay && room.isDuvetChange && !room.isEcoClean) {
            getCellForWrite(sheet, row, col + 4).setCellValue("●");
        }

        // 備考（本日清掃タブと同様、エコ部屋は「エコ清掃」／エコドアは「エコドア入室禁止」を
        // 明記し、手入力の備考と併記。エコ列と重複するが備考でも分かるようにする）
        String remark = roomRemarksMap.get(room.roomNumber);
        boolean hasRemark = (remark != null && !remark.isEmpty());
        String ecoText = "";
        if (room.isEcoClean) {
            ecoText = "エコドア".equals(room.ecoStatus) ? "エコドア入室禁止" : "エコ清掃";
        }
        String text;
        if (!ecoText.isEmpty() && hasRemark) {
            text = ecoText + "／" + remark;
        } else if (!ecoText.isEmpty()) {
            text = ecoText;
        } else {
            text = hasRemark ? remark : "";
        }
        if (!text.isEmpty()) {
            getCellForWrite(sheet, row, col + 5).setCellValue(text);
        }
    }

    /**
     * ★新規: 指示書タブのインスペクション（AE列）・TV点検（AG列）の数式を
     * エコ部屋のときだけ「×」が付くように修正する。
     * 原本の数式 =IF(L9="","","×") は、参照先のエコセルが完全な空白だと
     * OFFSETが 0 を返すため L9="" が偽になり、エコでない部屋にも×が付く。
     * =IF(L9="エコ","×","") に置き換えることで、エコ列に「エコ」と
     * 書かれた部屋（本ツールがエコ清掃部屋にのみ書き込む値）だけに×が付く。
     */
    private void fixInspectionFormulas(XSSFWorkbook workbook) {
        Sheet sheet = workbook.getSheet("指示書");
        if (sheet == null) {
            return;
        }
        // 部屋行は9〜26行目（0始まり8〜25）。AE=0始まり30列、AG=0始まり32列
        for (int r = 8; r <= 25; r++) {
            String formula = "IF(L" + (r + 1) + "=\"エコ\",\"×\",\"\")";
            getCellForWrite(sheet, r, 30).setCellFormula(formula);
            getCellForWrite(sheet, r, 32).setCellFormula(formula);
        }
    }

    /**
     * ★新規: 指示書タブの記入欄の数式を、参照先が空欄のときに空欄のまま
     * 表示されるように修正する。対象は次の5か所。
     *   ・担当リネン庫（在庫確認）（E33）
     *   ・ドンディス確認拭き上げ補充担当（E30）
     *   ・大浴場清掃（H27）
     *   ・スポット清掃（H28）
     *   ・連絡事項（全体）＝共通備考（O33）
     * 原本の数式（=OFFSET(...) や =指示書作成シート!N2）は、参照先が空白だと
     * 0 を返すため、記入なしの欄に「0」と表示される（例: リネン庫担当なしのスタッフ）。
     * 末尾に &"" を付けて文字列化することで、空欄は空欄のまま表示される
     * （「3F」「別2F」などの値はそのまま表示される）。
     */
    private void fixBlankZeroFormulas(XSSFWorkbook workbook) {
        Sheet sheet = workbook.getSheet("指示書");
        if (sheet == null) {
            return;
        }
        // 0始まりの {行, 列}: E33, E30, H27, H28, O33
        int[][] targets = {{32, 4}, {29, 4}, {26, 7}, {27, 7}, {32, 14}};
        for (int[] t : targets) {
            Row row = sheet.getRow(t[0]);
            Cell cell = (row != null) ? row.getCell(t[1]) : null;
            if (cell == null || cell.getCellType() != CellType.FORMULA) {
                continue;   // 原本のレイアウトが想定と違う場合は触らない
            }
            String formula = cell.getCellFormula();
            if (formula.endsWith("&\"\"")) {
                continue;   // 修正済み
            }
            cell.setCellFormula(formula + "&\"\"");
        }
    }

    /**
     * ★新規: 清掃指示書に書く部屋タイプ表記へ変換する。
     * 別館（グランドアネックス）の正式タイプを簡略表記にする。
     *   ANS→S / AND→D / ANT→T / ADT→DT（ABF・本館のタイプはそのまま）
     */
    private static String toInstructionDisplayType(String rawType) {
        switch (rawType) {
            case "ANS": return "S";
            case "AND": return "D";
            case "ANT": return "T";
            case "ADT": return "DT";
            default:    return rawType;
        }
    }

    /**
     * ★新規: 指示書タブの清掃報告用タイプ（AJ列）の数式を、マスタに無い表示タイプでも
     * 集計できるように修正する。
     * 原本の数式はタイプ（F列）をマスタの「部屋タイプ表示」から検索して清掃報告用タイプに
     * 変換するが、別館の簡略表記（T・DT）はマスタに無く空欄になり、指示書上部の
     * タイプ別清掃数から漏れてしまう。マスタに無い場合は表示タイプ自体を使う。
     */
    private void fixReportTypeFormulas(XSSFWorkbook workbook) {
        Sheet sheet = workbook.getSheet("指示書");
        if (sheet == null) {
            return;
        }
        // 部屋行は9〜26行目（0始まり8〜25）。AJ=0始まり35列
        for (int r = 8; r <= 25; r++) {
            String f = "指示書!F" + (r + 1);
            getCellForWrite(sheet, r, 35).setCellFormula(
                    "IFERROR(INDEX(マスタ!$D$8:$F$87,MATCH(" + f
                            + ",マスタ!$D$8:$D$87,0),3),T(" + f + "))");
        }
    }

    /**
     * ★新規: 大浴場担当スタッフの「大浴場清掃」欄に書く「他の大浴場担当スタッフの担当フロア一覧」を整形する。
     * 大浴場担当（bathCleaningType が NONE 以外）のスタッフに対してのみ、
     * 「花子さん→2階・3階、太郎さん→別館1階、…」の形式で、
     * 本人以外の大浴場担当スタッフとその通常清掃の担当フロアを列挙する。
     * エコ清掃の部屋しかない階は「通常清掃の担当フロア」ではないため列挙しない。
     * 大浴場担当でない場合・列挙対象がいない場合は空文字を返す。
     */
    private String formatOtherStaffFloorsForBath(StaffData staff) {
        if (staff.bathCleaningType == null
                || staff.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (StaffData other : getSortedStaffList()) {
            if (other.name.equals(staff.name)) {
                continue;
            }
            // 大浴場担当でないスタッフは列挙しない
            if (other.bathCleaningType == null
                    || other.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                continue;
            }
            List<Integer> floors = new ArrayList<>();
            if (other.detailedRoomsByFloor != null) {
                for (Map.Entry<Integer, List<FileProcessor.Room>> e
                        : other.detailedRoomsByFloor.entrySet()) {
                    boolean hasNormalRoom = e.getValue() != null
                            && e.getValue().stream().anyMatch(r -> !r.isEcoClean);
                    if (hasNormalRoom) {
                        floors.add(e.getKey());
                    }
                }
            }
            if (floors.isEmpty()) {
                continue;
            }
            Collections.sort(floors);
            StringBuilder floorSb = new StringBuilder();
            for (int i = 0; i < floors.size(); i++) {
                if (i > 0) {
                    floorSb.append("・");
                }
                int f = floors.get(i);
                if (f <= 20) {
                    floorSb.append(f).append("階");
                } else {
                    floorSb.append("別館").append(f - 20).append("階");
                }
            }
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(displayName(other.name)).append("さん→").append(floorSb);
        }
        return sb.toString();
    }

    /**
     * ★新規: リネン庫担当階を「2,8F」形式で整形する（別館は「別1」表記）。
     * 従来の本日清掃出力と同じ表記ルール。担当なしは空文字を返す。
     */
    private String formatLinenFloors(StaffData staff) {
        if (!staff.isLinenClosetCleaning || staff.linenClosetFloors == null
                || staff.linenClosetFloors.isEmpty()) {
            return "";
        }
        List<Integer> sortedFloors = new ArrayList<>(staff.linenClosetFloors);
        Collections.sort(sortedFloors);
        StringBuilder floorSb = new StringBuilder();
        for (int i = 0; i < sortedFloors.size(); i++) {
            if (i > 0) floorSb.append(",");
            int f = sortedFloors.get(i);
            if (f > 20) {
                floorSb.append("別").append(f - 20);
            } else {
                floorSb.append(f);
            }
        }
        floorSb.append("F");
        return floorSb.toString();
    }

    /** ★新規: 行・セルを（無ければ作って）取得する */
    private Cell getCellForWrite(Sheet sheet, int rowIdx, int colIdx) {
        Row row = sheet.getRow(rowIdx);
        if (row == null) {
            row = sheet.createRow(rowIdx);
        }
        return row.getCell(colIdx, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
    }


    /**
     * シートの既存データをクリア
     */
    private void clearSheetData(Sheet sheet) {
        int lastRow = sheet.getLastRowNum();
        for (int i = lastRow; i >= 0; i--) {
            Row row = sheet.getRow(i);
            if (row != null) {
                sheet.removeRow(row);
            }
        }
    }

    // =========================================================================
    // ★★新規: キー受け渡し書（本館【原本】・別館【原本】）への担当者名 自動記入
    // =========================================================================

    /** キー受け渡し書のシート名（本館） */
    private static final String KEY_HANDOVER_SHEET_MAIN = "本館【原本】";

    /** キー受け渡し書のシート名（別館） */
    private static final String KEY_HANDOVER_SHEET_ANNEX = "別館【原本】";

    /**
     * キー受け渡し書のB列ラベル判定パターン。
     * 例:「2F　1　リ」「10F　3」（全角スペースは半角に正規化してから判定する）
     *   group(1)=階数, group(2)=枠番号, group(3)=リネン枠マーク「リ」（任意・判定には枠番号1を使用）
     * 「大浴場」「通行用ｶｰﾄﾞｷｰ」「清掃場所」「本館/別館」「注意書き」には一致しないため、
     * それらの行には何も書き込まれない。
     */
    private static final java.util.regex.Pattern KEY_HANDOVER_LABEL_PATTERN =
            java.util.regex.Pattern.compile("^(\\d{1,2})F\\s+(\\d)\\s*(リ)?$");

    /**
     * 本館【原本】・別館【原本】の両シートのA列へ担当者名を書き込む。
     * 記入ルール:
     *   枠1（〇F 1 リ）: その階のリネン庫担当者（その階の清掃なしでリネン庫のみ担当の人も含む）。
     *                    リネン庫担当がいない階は空欄のまま。
     *   枠2・枠3       : リネン庫担当者以外でその階を清掃するスタッフ（並びはgetSortedStaffList()順）。
     *                    枠に入り切らないスタッフは記入しない（あぶれ）。
     *   ピンク塗り     : 名前を記入したセルのうち、そのスタッフが大浴場担当
     *                    （NORMAL/湯抜きあり）の場合のみ、凡例（本館A8）と同じ色で塗りつぶす。
     *
     * @param workbook 原本のコピーとして開いたワークブック
     */
    private void writeKeyHandoverSheets(XSSFWorkbook workbook) {
        XSSFColor bathColor = resolveBathLegendColor(workbook);

        // ピンク塗りスタイルのキャッシュ（元スタイルindex → 塗りつぶし追加済みスタイル）
        // セルスタイルはワークブック単位のため、両シートで共有してスタイルの増殖を防ぐ
        Map<Integer, XSSFCellStyle> bathStyleCache = new HashMap<>();

        writeKeyHandoverSheet(workbook, KEY_HANDOVER_SHEET_MAIN, false, bathColor, bathStyleCache);
        writeKeyHandoverSheet(workbook, KEY_HANDOVER_SHEET_ANNEX, true, bathColor, bathStyleCache);
    }

    /**
     * キー受け渡し書1シート分の書き込み処理。
     * B列のラベル（結合セルの左上）を走査し、パターンに一致した行のA列セルにのみ名前を書き込む。
     * B列ラベル自体・C列以降・結合セル構造・列幅には一切触れない。
     *
     * @param workbook       書き込み先ワークブック
     * @param sheetName      シート名（本館【原本】または別館【原本】）
     * @param isAnnex        別館か（true: floorKey = 実階+20 で照合する）
     * @param bathColor      大浴場担当セルの塗りつぶし色
     * @param bathStyleCache ピンク塗りスタイルのキャッシュ（両シート共有）
     */
    private void writeKeyHandoverSheet(XSSFWorkbook workbook, String sheetName, boolean isAnnex,
                                       XSSFColor bathColor, Map<Integer, XSSFCellStyle> bathStyleCache) {
        Sheet sheet = workbook.getSheet(sheetName);
        if (sheet == null) {
            // シートが無い場合はスキップ（清掃指示書自体の出力は継続させる）
            System.err.println("キー受け渡し書シートが見つからないためスキップします: " + sheetName);
            return;
        }

        List<StaffData> sortedStaff = getSortedStaffList();

        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            // B列（index=1）のラベルを判定（3行結合セルの値は左上セルにのみ入っている）
            Cell labelCell = row.getCell(1);
            if (labelCell == null || labelCell.getCellType() != CellType.STRING) continue;

            String label = labelCell.getStringCellValue();
            if (label == null) continue;

            // 全角スペースを半角に正規化してからパターン判定
            String normalized = label.replace('\u3000', ' ').trim();
            java.util.regex.Matcher m = KEY_HANDOVER_LABEL_PATTERN.matcher(normalized);
            if (!m.matches()) continue;

            int floor = Integer.parseInt(m.group(1));
            int slot = Integer.parseInt(m.group(2));
            int floorKey = isAnnex ? floor + 20 : floor;   // 別館は実階+20が内部キー

            // その階のリネン庫担当者（枠1用。枠2/3の除外判定にも使用）
            StaffData linenStaff = findLinenStaffForFloor(floorKey, sortedStaff);

            StaffData target;
            if (slot == 1) {
                // 枠1（リ枠）: リネン庫担当者。いない階は空欄のまま（枠2から記入される）
                target = linenStaff;
            } else {
                // 枠2・枠3: リネン庫担当者以外でその階を清掃するスタッフ
                List<StaffData> cleaners = findCleaningStaffForFloor(floorKey, sortedStaff, linenStaff);
                int idx = slot - 2;   // 枠2→0番目、枠3→1番目
                target = (idx >= 0 && idx < cleaners.size()) ? cleaners.get(idx) : null;
                // 4人以上いる場合、枠に入り切らないスタッフは記入しない（あぶれてOKの仕様）
            }

            if (target == null || target.name == null || target.name.isEmpty()) continue;

            // A列（index=0）の結合セル左上に名前を書き込む
            Cell nameCell = row.getCell(0, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
            nameCell.setCellValue(displayName(target.name));

            // 大浴場担当（NORMAL/湯抜きあり）のスタッフのみセルをピンクで塗りつぶす
            if (target.bathCleaningType != null &&
                    target.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                applyBathStaffFill(workbook, nameCell, bathColor, bathStyleCache);
            }
        }
    }

    /**
     * 指定階（floorKey）のリネン庫担当者を返す。
     * その階を清掃しない（リネン庫のみ担当の）スタッフも対象。
     * 通常は1階につき1名だが、万一複数いる場合はgetSortedStaffList()順の先頭を返す。
     *
     * @return リネン庫担当者。いない場合は null
     */
    private StaffData findLinenStaffForFloor(int floorKey, List<StaffData> sortedStaff) {
        for (StaffData staff : sortedStaff) {
            if (staff.linenClosetFloors != null && staff.linenClosetFloors.contains(floorKey)) {
                return staff;
            }
        }
        return null;
    }

    /**
     * 指定階（floorKey）を清掃するスタッフの一覧を返す（getSortedStaffList()順）。
     * 枠1に入るリネン庫担当者は除外する。
     *
     * @param linenStaff 枠1に記入するリネン庫担当者（除外対象。nullの場合は除外なし）
     */
    private List<StaffData> findCleaningStaffForFloor(int floorKey, List<StaffData> sortedStaff,
                                                      StaffData linenStaff) {
        List<StaffData> result = new ArrayList<>();
        for (StaffData staff : sortedStaff) {
            if (staff == linenStaff) continue;
            if (staffCleansFloor(staff, floorKey)) {
                result.add(staff);
            }
        }
        return result;
    }

    /**
     * スタッフが指定階（floorKey）の清掃を担当しているか判定する。
     * 部屋番号割り当て済みの詳細データ（detailedRoomsByFloor）を優先し、
     * 未生成の場合のみ担当階リスト（floors）で判定するフォールバックを持つ。
     */
    private boolean staffCleansFloor(StaffData staff, int floorKey) {
        if (staff.detailedRoomsByFloor != null && !staff.detailedRoomsByFloor.isEmpty()) {
            List<FileProcessor.Room> rooms = staff.detailedRoomsByFloor.get(floorKey);
            return rooms != null && !rooms.isEmpty();
        }
        // フォールバック: 詳細部屋データ未生成の場合は担当階リストで判定
        return staff.floors != null && staff.floors.contains(floorKey);
    }

    /**
     * 大浴場担当スタッフの名前セルにピンクの塗りつぶしを適用する。
     * セルの既存スタイルを複製（cloneStyleFrom）して塗りつぶしのみ追加するため、
     * 罫線・フォント・配置などの原本の書式はそのまま維持される。
     * 同じ元スタイルに対する複製はキャッシュから再利用し、スタイルの増殖を防ぐ。
     */
    private void applyBathStaffFill(XSSFWorkbook workbook, Cell cell, XSSFColor bathColor,
                                    Map<Integer, XSSFCellStyle> bathStyleCache) {
        CellStyle baseStyle = cell.getCellStyle();
        int baseIndex = (baseStyle != null) ? baseStyle.getIndex() : -1;

        XSSFCellStyle bathStyle = bathStyleCache.get(baseIndex);
        if (bathStyle == null) {
            bathStyle = workbook.createCellStyle();
            if (baseStyle != null) {
                bathStyle.cloneStyleFrom(baseStyle);
            }
            bathStyle.setFillForegroundColor(bathColor);
            bathStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            bathStyleCache.put(baseIndex, bathStyle);
        }
        cell.setCellStyle(bathStyle);
    }

    /**
     * 大浴場担当のピンク色を取得する。
     * 本館【原本】の凡例セルA8（「ピンク色 大浴場担当」）の塗りつぶし色をそのまま使用し、
     * 取得できない場合のみ凡例と同じRGB（FF66FF）にフォールバックする。
     */
    private XSSFColor resolveBathLegendColor(XSSFWorkbook workbook) {
        try {
            Sheet mainSheet = workbook.getSheet(KEY_HANDOVER_SHEET_MAIN);
            if (mainSheet != null) {
                Row legendRow = mainSheet.getRow(7);   // 8行目（セルA8）
                if (legendRow != null) {
                    Cell legendCell = legendRow.getCell(0);   // A列
                    if (legendCell != null && legendCell.getCellStyle() instanceof XSSFCellStyle) {
                        XSSFCellStyle style = (XSSFCellStyle) legendCell.getCellStyle();
                        if (style.getFillPattern() == FillPatternType.SOLID_FOREGROUND) {
                            XSSFColor color = style.getFillForegroundColorColor();
                            if (color != null) {
                                return color;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("凡例セル(A8)のピンク色取得に失敗したため既定色を使用します: " + e.getMessage());
        }
        // フォールバック: 原本の凡例と同じRGB（ARGB=FFFF66FF）
        return new XSSFColor(new byte[]{(byte) 0xFF, (byte) 0x66, (byte) 0xFF}, null);
    }

    /**
     * 行を取得（なければ作成）
     */
    private Row getOrCreateRow(Sheet sheet, int rowIndex) {
        Row row = sheet.getRow(rowIndex);
        if (row == null) {
            row = sheet.createRow(rowIndex);
        }
        return row;
    }


    private void writeRoomData(Row row, String staffName, FileProcessor.Room room) {
        // A列: 担当
        Cell cellStaff = row.createCell(0);
        cellStaff.setCellValue(staffName);

        // B列: 部屋番号
        Cell cellRoom = row.createCell(1);
        cellRoom.setCellValue(room.roomNumber);

        // C列: 連泊（状態が"3"なら連泊）
        Cell cellStay = row.createCell(2);
        if ("3".equals(room.roomStatus)) {
            cellStay.setCellValue("連泊");
        }

        // D列: エコ／備考
        Cell cellEco = row.createCell(3);
        String ecoText = "";
        if (room.isEcoClean) {
            ecoText = "エコドア".equals(room.ecoStatus) ? "エコドア入室禁止" : "エコ清掃";
        }
        String remark = roomRemarksMap.get(room.roomNumber);  // ★新規: 備考取得
        boolean hasRemark = (remark != null && !remark.isEmpty());

        if (!ecoText.isEmpty() && hasRemark) {
            cellEco.setCellValue(ecoText + "／" + remark);  // ★新規: 併記
        } else if (!ecoText.isEmpty()) {
            cellEco.setCellValue(ecoText);                  // 従来どおり
        } else if (hasRemark) {
            cellEco.setCellValue(remark);                   // ★新規: 備考のみ
        }
        // どちらもない場合は従来どおり空セル
    }

    private boolean isAtSetBoundary(int row) {
        // セット1-4の境界（0, 14, 28, 42）
        if (row < 56) {
            return row % 14 == 0;
        }
        // セット5以降の境界（56, 72, 88, ...）
        return (row - 56) % 16 == 0;
    }

    private int getNextSetBoundary(int currentRow) {
        // セット1-4の範囲内（行0-55）
        if (currentRow < 56) {
            int nextBoundary = ((currentRow / 14) + 1) * 14;
            // 56を超えない
            return Math.min(nextBoundary, 56);
        }
        // セット5以降
        int rowInLargeSets = currentRow - 56;
        return 56 + ((rowInLargeSets / 16) + 1) * 16;
    }

    // ★変更不要：既存のまま
    private void finishEditing() {
        int result = JOptionPane.showConfirmDialog(this,
                "編集を完了してよろしいですか？", "確認",
                JOptionPane.YES_NO_OPTION);

        if (result == JOptionPane.YES_OPTION) {
            dispose();
        }
    }
    /**
     * ★新規: 未割り当て部屋を取得
     */
    private List<FileProcessor.Room> getUnassignedRooms() {
        List<FileProcessor.Room> unassignedRooms = new ArrayList<>();

        if (processingResult.cleaningDataObj == null) {
            return unassignedRooms;
        }

        // 全清掃対象部屋を取得
        List<FileProcessor.Room> allRooms = new ArrayList<>(processingResult.cleaningDataObj.roomsToClean);

        // ★残し部屋(事前設定): 事前除外部屋も母集団に含める
        // （未割り当てダイアログで残し部屋から解除された場合に、未割り当てとして表示するため）
        if (processingResult.cleaningDataObj.preExcludedRooms != null) {
            allRooms.addAll(processingResult.cleaningDataObj.preExcludedRooms);
        }

        // 割り当て済み部屋番号を収集
        Set<String> assignedRoomNumbers = new HashSet<>();
        for (StaffData staff : staffDataMap.values()) {
            if (staff.detailedRoomsByFloor != null) {
                for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                    for (FileProcessor.Room room : rooms) {
                        assignedRoomNumbers.add(room.roomNumber);
                    }
                }
            }
        }

        // 残し部屋も除外
        assignedRoomNumbers.addAll(excludedRooms);

        // ★新規: 未割り当て発の残し部屋も除外
        assignedRoomNumbers.addAll(unassignedExcludedRooms);

        // 未割り当て部屋を特定
        for (FileProcessor.Room room : allRooms) {
            if (!assignedRoomNumbers.contains(room.roomNumber)) {
                unassignedRooms.add(room);
            }
        }

        // 部屋番号でソート
        unassignedRooms.sort(Comparator.comparing(r -> r.roomNumber));

        return unassignedRooms;
    }

    /**
     * ★新規: 未割り当て部屋ダイアログを表示
     */
    private void showUnassignedRoomsDialog() {
        List<FileProcessor.Room> unassignedRooms = getUnassignedRooms();

        // ★新規: 未割り当て発の残し部屋のRoomオブジェクトを収集
        List<FileProcessor.Room> unassignedExcludedRoomList = new ArrayList<>();
        if (processingResult.cleaningDataObj != null) {
            for (FileProcessor.Room room : processingResult.cleaningDataObj.roomsToClean) {
                if (unassignedExcludedRooms.contains(room.roomNumber)) {
                    unassignedExcludedRoomList.add(room);
                }
            }
            // ★残し部屋(事前設定): 事前除外部屋はroomsToCleanに含まれないため、別途収集する
            if (processingResult.cleaningDataObj.preExcludedRooms != null) {
                for (FileProcessor.Room room : processingResult.cleaningDataObj.preExcludedRooms) {
                    if (unassignedExcludedRooms.contains(room.roomNumber)) {
                        unassignedExcludedRoomList.add(room);
                    }
                }
            }
        }
        unassignedExcludedRoomList.sort(Comparator.comparing(r -> r.roomNumber));

        // ★修正: 未割り当ても未割り当て発の残し部屋もない場合のみ終了
        if (unassignedRooms.isEmpty() && unassignedExcludedRoomList.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "未割り当ての部屋はありません。\nすべての部屋が割り当て済みです。",
                    "未割り当て部屋", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        JDialog dialog = new JDialog(this, "未割り当て部屋", true);
        dialog.setLayout(new BorderLayout());

        // 上部パネル
        JPanel headerPanel = new JPanel(new BorderLayout());
        headerPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        JLabel headerLabel = new JLabel(String.format(
                "未割り当て部屋: %d室 / 残し部屋（未割り当て発）: %d室",
                unassignedRooms.size(), unassignedExcludedRoomList.size()));
        headerLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 14));
        headerPanel.add(headerLabel, BorderLayout.CENTER);
        dialog.add(headerPanel, BorderLayout.NORTH);

        // 中央パネル
        JPanel listPanel = new JPanel(new BorderLayout());
        listPanel.setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 10));

        // ★修正: 区分列を追加（未割り当て / 残し部屋）
        String[] columnNames = {"選択", "部屋番号", "部屋タイプ", "建物", "階", "状態", "エコ清掃", "区分"};
        DefaultTableModel unassignedTableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public Class<?> getColumnClass(int columnIndex) {
                if (columnIndex == 0) return Boolean.class;
                return String.class;
            }
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 0;
            }
        };

        // ★新規: 部屋番号→Roomの参照マップ（アクション時の検索用）
        Map<String, FileProcessor.Room> dialogRoomMap = new LinkedHashMap<>();

        for (FileProcessor.Room room : unassignedRooms) {
            Object[] rowData = {
                    false,
                    room.roomNumber,
                    detailedType(room),
                    room.building,
                    room.floor + "階",
                    room.getStatusDisplay(),
                    room.isEcoClean ? "エコ" : "",
                    "未割り当て"
            };
            unassignedTableModel.addRow(rowData);
            dialogRoomMap.put(room.roomNumber, room);
        }

        // ★新規: 未割り当て発の残し部屋を一覧の後半に表示
        for (FileProcessor.Room room : unassignedExcludedRoomList) {
            Object[] rowData = {
                    false,
                    room.roomNumber,
                    detailedType(room),
                    room.building,
                    room.floor + "階",
                    room.getStatusDisplay(),
                    room.isEcoClean ? "エコ" : "",
                    "残し部屋"
            };
            unassignedTableModel.addRow(rowData);
            dialogRoomMap.put(room.roomNumber, room);
        }

        JTable unassignedTable = new JTable(unassignedTableModel);
        unassignedTable.setRowHeight(25);
        unassignedTable.getColumnModel().getColumn(0).setPreferredWidth(50);
        unassignedTable.getColumnModel().getColumn(1).setPreferredWidth(80);
        unassignedTable.getColumnModel().getColumn(2).setPreferredWidth(80);
        unassignedTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        unassignedTable.getColumnModel().getColumn(4).setPreferredWidth(60);
        unassignedTable.getColumnModel().getColumn(5).setPreferredWidth(100);
        unassignedTable.getColumnModel().getColumn(6).setPreferredWidth(70);
        unassignedTable.getColumnModel().getColumn(7).setPreferredWidth(80);

        DefaultTableCellRenderer centerRenderer = new DefaultTableCellRenderer();
        centerRenderer.setHorizontalAlignment(JLabel.CENTER);
        for (int i = 1; i < columnNames.length; i++) {
            unassignedTable.getColumnModel().getColumn(i).setCellRenderer(centerRenderer);
        }

        JScrollPane scrollPane = new JScrollPane(unassignedTable);
        scrollPane.setPreferredSize(new Dimension(600, 300));
        listPanel.add(scrollPane, BorderLayout.CENTER);

        // 全選択/全解除
        JPanel selectPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton selectAllButton = new JButton("全選択");
        selectAllButton.addActionListener(e -> {
            for (int i = 0; i < unassignedTableModel.getRowCount(); i++) {
                unassignedTableModel.setValueAt(true, i, 0);
            }
        });
        JButton deselectAllButton = new JButton("全解除");
        deselectAllButton.addActionListener(e -> {
            for (int i = 0; i < unassignedTableModel.getRowCount(); i++) {
                unassignedTableModel.setValueAt(false, i, 0);
            }
        });
        selectPanel.add(selectAllButton);
        selectPanel.add(deselectAllButton);
        listPanel.add(selectPanel, BorderLayout.SOUTH);

        dialog.add(listPanel, BorderLayout.CENTER);

        // 下部パネル（★修正: 2段構成に変更。上段=スタッフ割り当て、下段=残し部屋操作）
        JPanel bottomPanel = new JPanel(new GridLayout(2, 1));
        bottomPanel.setBorder(BorderFactory.createEmptyBorder(5, 10, 10, 10));

        JPanel assignRowPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 5));

        JLabel staffLabel = new JLabel("割り当て先スタッフ:");
        staffLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 12));
        assignRowPanel.add(staffLabel);

        String[] staffNames = staffDataMap.keySet().toArray(new String[0]);
        Arrays.sort(staffNames);
        JComboBox<String> staffCombo = new JComboBox<>(staffNames);
        applyStaffNameRenderer(staffCombo);
        staffCombo.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 12));
        assignRowPanel.add(staffCombo);

        JButton assignButton = new JButton("選択部屋を割り当て");
        assignButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        assignButton.setBackground(new java.awt.Color(100, 200, 100));
        assignButton.addActionListener(e -> {
            String selectedStaff = (String) staffCombo.getSelectedItem();
            if (selectedStaff == null) {
                JOptionPane.showMessageDialog(dialog,
                        "スタッフを選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            List<FileProcessor.Room> selectedRooms = new ArrayList<>();
            List<String> excludedSelected = new ArrayList<>();  // ★新規: 選択された残し部屋行
            for (int i = 0; i < unassignedTableModel.getRowCount(); i++) {
                Boolean selected = (Boolean) unassignedTableModel.getValueAt(i, 0);
                if (selected != null && selected) {
                    String roomNumber = (String) unassignedTableModel.getValueAt(i, 1);
                    String kubun = (String) unassignedTableModel.getValueAt(i, 7);
                    // ★新規: 残し部屋行はスタッフ割り当ての対象外
                    if ("残し部屋".equals(kubun)) {
                        excludedSelected.add(roomNumber);
                        continue;
                    }
                    FileProcessor.Room room = dialogRoomMap.get(roomNumber);
                    if (room != null) {
                        selectedRooms.add(room);
                    }
                }
            }

            // ★新規: 残し部屋行が含まれる場合はエラー
            if (!excludedSelected.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "残し部屋に設定された部屋が選択に含まれています:\n" +
                                String.join(", ", excludedSelected) +
                                "\n先に「選択部屋を残し部屋から戻す」を行ってください。",
                        "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            if (selectedRooms.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "割り当てる部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("%d室を「%s」に割り当てますか？", selectedRooms.size(), selectedStaff),
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                assignRoomsToStaff(selectedStaff, selectedRooms);
                refreshTable();
                dialog.dispose();
                statusLabel.setText(String.format("%d室を「%s」に割り当てました",
                        selectedRooms.size(), selectedStaff));
            }
        });
        assignRowPanel.add(assignButton);

        bottomPanel.add(assignRowPanel);

        // ★新規: 残し部屋操作の段
        JPanel excludeRowPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 5));

        JButton toExcludedButton = new JButton("選択部屋を残し部屋へ");
        toExcludedButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        toExcludedButton.setBackground(new java.awt.Color(255, 200, 100));  // 残し部屋設定ボタンと同系色
        toExcludedButton.addActionListener(e -> {
            List<String> targetRooms = new ArrayList<>();
            List<String> stayoverRooms = new ArrayList<>();   // ★連泊部屋（移動不可）
            List<String> alreadyExcluded = new ArrayList<>();

            for (int i = 0; i < unassignedTableModel.getRowCount(); i++) {
                Boolean selected = (Boolean) unassignedTableModel.getValueAt(i, 0);
                if (selected != null && selected) {
                    String roomNumber = (String) unassignedTableModel.getValueAt(i, 1);
                    String kubun = (String) unassignedTableModel.getValueAt(i, 7);
                    if ("残し部屋".equals(kubun)) {
                        alreadyExcluded.add(roomNumber);
                        continue;
                    }
                    FileProcessor.Room room = dialogRoomMap.get(roomNumber);
                    // ★連泊部屋（状態"3"）は残し部屋にできない
                    if (room != null && "3".equals(room.roomStatus)) {
                        stayoverRooms.add(roomNumber);
                        continue;
                    }
                    targetRooms.add(roomNumber);
                }
            }

            if (!stayoverRooms.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "連泊部屋は残し部屋に設定できません:\n" + String.join(", ", stayoverRooms),
                        "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!alreadyExcluded.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "既に残し部屋の部屋が選択に含まれています:\n" + String.join(", ", alreadyExcluded),
                        "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (targetRooms.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "残し部屋にする部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("%d室を残し部屋にしますか？", targetRooms.size()),
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                unassignedExcludedRooms.addAll(targetRooms);
                refreshTable();  // サマリーの残し部屋数表示を更新
                dialog.dispose();
                statusLabel.setText(String.format("%d室を残し部屋にしました", targetRooms.size()));
                showUnassignedRoomsDialog();  // 最新状態でダイアログを再表示
            }
        });
        excludeRowPanel.add(toExcludedButton);

        JButton fromExcludedButton = new JButton("選択部屋を残し部屋から戻す");
        fromExcludedButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        fromExcludedButton.addActionListener(e -> {
            List<String> targetRooms = new ArrayList<>();
            List<String> notExcluded = new ArrayList<>();

            for (int i = 0; i < unassignedTableModel.getRowCount(); i++) {
                Boolean selected = (Boolean) unassignedTableModel.getValueAt(i, 0);
                if (selected != null && selected) {
                    String roomNumber = (String) unassignedTableModel.getValueAt(i, 1);
                    String kubun = (String) unassignedTableModel.getValueAt(i, 7);
                    if ("残し部屋".equals(kubun)) {
                        targetRooms.add(roomNumber);
                    } else {
                        notExcluded.add(roomNumber);
                    }
                }
            }

            if (!notExcluded.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "残し部屋ではない部屋が選択に含まれています:\n" + String.join(", ", notExcluded),
                        "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (targetRooms.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "残し部屋から戻す部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("%d室を残し部屋から未割り当てに戻しますか？", targetRooms.size()),
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                targetRooms.forEach(unassignedExcludedRooms::remove);
                refreshTable();  // サマリーの残し部屋数表示を更新
                dialog.dispose();
                statusLabel.setText(String.format("%d室を残し部屋から戻しました", targetRooms.size()));
                showUnassignedRoomsDialog();  // 最新状態でダイアログを再表示
            }
        });
        excludeRowPanel.add(fromExcludedButton);

        JButton closeButton = new JButton("閉じる");
        closeButton.addActionListener(e -> dialog.dispose());
        excludeRowPanel.add(closeButton);

        bottomPanel.add(excludeRowPanel);

        dialog.add(bottomPanel, BorderLayout.SOUTH);

        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    /**
     * ★新規: 部屋をスタッフに割り当て
     */
    private void assignRoomsToStaff(String staffName, List<FileProcessor.Room> rooms) {
        StaffData staffData = staffDataMap.get(staffName);
        if (staffData == null) {
            JOptionPane.showMessageDialog(this,
                    "スタッフデータが見つかりません: " + staffName,
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        for (FileProcessor.Room room : rooms) {
            int floor = room.floor;

            if (staffData.detailedRoomsByFloor == null) {
                staffData.detailedRoomsByFloor = new HashMap<>();
            }

            List<FileProcessor.Room> floorRooms = staffData.detailedRoomsByFloor
                    .computeIfAbsent(floor, k -> new ArrayList<>());

            boolean alreadyExists = floorRooms.stream()
                    .anyMatch(r -> r.roomNumber.equals(room.roomNumber));
            if (!alreadyExists) {
                floorRooms.add(room);
            }

            // ★新規: 元データにも反映する
            // （残し部屋設定の適用時は元データから再構築されるため、反映しないと手動割り当てが消えてしまう）
            // ※元データが未構築（空）の段階では反映しない。後のassignRoomNumbersによる初期保存を妨げないため。
            if (staffData.originalDetailedRoomsByFloor != null
                    && !staffData.originalDetailedRoomsByFloor.isEmpty()) {
                List<FileProcessor.Room> origFloorRooms = staffData.originalDetailedRoomsByFloor
                        .computeIfAbsent(floor, k -> new ArrayList<>());
                boolean existsInOriginal = origFloorRooms.stream()
                        .anyMatch(r -> r.roomNumber.equals(room.roomNumber));
                if (!existsInOriginal) {
                    origFloorRooms.add(room);
                }
            }

            if (!staffData.floors.contains(floor)) {
                staffData.floors.add(floor);
                Collections.sort(staffData.floors);
            }
        }

        staffData.calculateExtendedMetrics();
        recalculateStaffPoints(staffData);
    }

    /**
     * ★新規: ウォークイン候補の部屋を取得
     * ウォークイン部屋（状態"0"）のうち、まだどのスタッフにも割り当てられておらず、
     * 残し部屋にもなっていない部屋を返す。
     * ※故障部屋、および「故障部屋・ウォークイン清掃設定」で清掃対象に追加済みの部屋は
     *   FileProcessor側でunsoldRoomsに含まれないため、ここには現れない。
     */
    private List<FileProcessor.Room> getWalkInCandidateRooms() {
        List<FileProcessor.Room> candidates = new ArrayList<>();

        if (processingResult.cleaningDataObj == null) {
            return candidates;
        }

        // 既にスタッフへ割り当て済みの部屋番号を収集（ウォークイン割り当て後の再表示対策）
        Set<String> assignedRoomNumbers = new HashSet<>();
        for (StaffData staff : staffDataMap.values()) {
            if (staff.detailedRoomsByFloor != null) {
                for (List<FileProcessor.Room> rooms : staff.detailedRoomsByFloor.values()) {
                    for (FileProcessor.Room room : rooms) {
                        assignedRoomNumbers.add(room.roomNumber);
                    }
                }
            }
        }

        // 残し部屋も除外（残し部屋設定でウォークイン部屋が外された場合の重複防止）
        assignedRoomNumbers.addAll(excludedRooms);
        assignedRoomNumbers.addAll(unassignedExcludedRooms);

        for (FileProcessor.Room room : processingResult.cleaningDataObj.unsoldRooms) {
            if (!assignedRoomNumbers.contains(room.roomNumber)) {
                candidates.add(room);
            }
        }

        candidates.sort(Comparator.comparing(r -> r.roomNumber));
        return candidates;
    }

    /**
     * ★新規: ウォークインダイアログを表示
     * ウォークイン部屋を一覧表示し、部屋ごとに区分（out / エコ）を選択してスタッフへ割り当てる。
     * outは状態"2"（チェックアウト）の通常部屋、エコはエコ清掃フラグONの部屋として登録される。
     */
    private void showWalkInDialog() {
        List<FileProcessor.Room> walkInRooms = getWalkInCandidateRooms();

        if (walkInRooms.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "ウォークイン可能な未販売部屋はありません。",
                    "ウォークイン", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        JDialog dialog = new JDialog(this, "ウォークイン", true);
        dialog.setLayout(new BorderLayout());

        // 上部パネル
        JPanel headerPanel = new JPanel(new BorderLayout());
        headerPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        JLabel headerLabel = new JLabel(String.format(
                "未販売部屋: %d室 （チェックと区分を設定してスタッフに割り当てできます）",
                walkInRooms.size()));
        headerLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 14));
        headerPanel.add(headerLabel, BorderLayout.CENTER);
        dialog.add(headerPanel, BorderLayout.NORTH);

        // 中央パネル
        JPanel listPanel = new JPanel(new BorderLayout());
        listPanel.setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 10));

        String[] columnNames = {"選択", "部屋番号", "部屋タイプ", "建物", "階", "区分"};
        DefaultTableModel walkInTableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public Class<?> getColumnClass(int columnIndex) {
                if (columnIndex == 0) return Boolean.class;
                return String.class;
            }
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 0 || column == 5;  // 選択と区分のみ編集可
            }
        };

        for (FileProcessor.Room room : walkInRooms) {
            Object[] rowData = {
                    false,
                    room.roomNumber,
                    detailedType(room),
                    room.building,
                    room.floor + "階",
                    "out"  // 区分のデフォルトはout
            };
            walkInTableModel.addRow(rowData);
        }

        JTable walkInTable = new JTable(walkInTableModel);
        walkInTable.setRowHeight(25);
        walkInTable.getColumnModel().getColumn(0).setPreferredWidth(50);
        walkInTable.getColumnModel().getColumn(1).setPreferredWidth(80);
        walkInTable.getColumnModel().getColumn(2).setPreferredWidth(80);
        walkInTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        walkInTable.getColumnModel().getColumn(4).setPreferredWidth(60);
        walkInTable.getColumnModel().getColumn(5).setPreferredWidth(80);

        // 区分列はプルダウン（out / エコ）で編集
        JComboBox<String> kubunCombo = new JComboBox<>(new String[]{"out", "エコ"});
        kubunCombo.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 12));
        walkInTable.getColumnModel().getColumn(5)
                .setCellEditor(new javax.swing.DefaultCellEditor(kubunCombo));

        DefaultTableCellRenderer centerRenderer = new DefaultTableCellRenderer();
        centerRenderer.setHorizontalAlignment(JLabel.CENTER);
        for (int i = 1; i < columnNames.length; i++) {
            walkInTable.getColumnModel().getColumn(i).setCellRenderer(centerRenderer);
        }

        JScrollPane scrollPane = new JScrollPane(walkInTable);
        scrollPane.setPreferredSize(new Dimension(550, 300));
        listPanel.add(scrollPane, BorderLayout.CENTER);

        // 全選択/全解除
        JPanel selectPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton selectAllButton = new JButton("全選択");
        selectAllButton.addActionListener(e -> {
            for (int i = 0; i < walkInTableModel.getRowCount(); i++) {
                walkInTableModel.setValueAt(true, i, 0);
            }
        });
        JButton deselectAllButton = new JButton("全解除");
        deselectAllButton.addActionListener(e -> {
            for (int i = 0; i < walkInTableModel.getRowCount(); i++) {
                walkInTableModel.setValueAt(false, i, 0);
            }
        });
        selectPanel.add(selectAllButton);
        selectPanel.add(deselectAllButton);
        listPanel.add(selectPanel, BorderLayout.SOUTH);

        dialog.add(listPanel, BorderLayout.CENTER);

        // 下部パネル
        JPanel bottomPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 10));
        bottomPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JLabel staffLabel = new JLabel("割り当て先スタッフ:");
        staffLabel.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 12));
        bottomPanel.add(staffLabel);

        String[] staffNames = staffDataMap.keySet().toArray(new String[0]);
        Arrays.sort(staffNames);
        JComboBox<String> staffCombo = new JComboBox<>(staffNames);
        applyStaffNameRenderer(staffCombo);
        staffCombo.setFont(new java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 12));
        bottomPanel.add(staffCombo);

        JButton assignButton = new JButton("選択部屋を割り当て");
        assignButton.setFont(new java.awt.Font("MS Gothic", java.awt.Font.BOLD, 12));
        assignButton.setBackground(new java.awt.Color(100, 200, 100));
        assignButton.addActionListener(e -> {
            // 編集中のセルがある場合は確定させる（区分プルダウン編集途中の値を反映）
            if (walkInTable.isEditing()) {
                walkInTable.getCellEditor().stopCellEditing();
            }

            String selectedStaff = (String) staffCombo.getSelectedItem();
            if (selectedStaff == null) {
                JOptionPane.showMessageDialog(dialog,
                        "スタッフを選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            List<FileProcessor.Room> selectedRooms = new ArrayList<>();
            int ecoCount = 0;
            for (int i = 0; i < walkInTableModel.getRowCount(); i++) {
                Boolean selected = (Boolean) walkInTableModel.getValueAt(i, 0);
                if (selected != null && selected) {
                    String roomNumber = (String) walkInTableModel.getValueAt(i, 1);
                    String kubun = (String) walkInTableModel.getValueAt(i, 5);
                    boolean isEco = "エコ".equals(kubun);
                    if (isEco) ecoCount++;

                    for (FileProcessor.Room room : walkInRooms) {
                        if (room.roomNumber.equals(roomNumber)) {
                            // 区分に応じたRoomを生成して割り当て
                            // out: 状態"2"（チェックアウト）の通常部屋 / エコ: エコ清掃フラグON
                            FileProcessor.Room assignRoom = new FileProcessor.Room(
                                    room.roomNumber, room.roomType, isEco, false, "2",
                                    null, room.rawRoomType);
                            selectedRooms.add(assignRoom);
                            break;
                        }
                    }
                }
            }

            if (selectedRooms.isEmpty()) {
                JOptionPane.showMessageDialog(dialog,
                        "割り当てる部屋を選択してください", "エラー", JOptionPane.WARNING_MESSAGE);
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(dialog,
                    String.format("%d室（out: %d室 / エコ: %d室）を「%s」に割り当てますか？",
                            selectedRooms.size(), selectedRooms.size() - ecoCount, ecoCount, selectedStaff),
                    "確認", JOptionPane.YES_NO_OPTION);

            if (confirm == JOptionPane.YES_OPTION) {
                assignRoomsToStaff(selectedStaff, selectedRooms);
                refreshTable();
                dialog.dispose();
                statusLabel.setText(String.format("ウォークイン: %d室を「%s」に割り当てました",
                        selectedRooms.size(), selectedStaff));
            }
        });
        bottomPanel.add(assignButton);

        JButton closeButton = new JButton("閉じる");
        closeButton.addActionListener(e -> dialog.dispose());
        bottomPanel.add(closeButton);

        dialog.add(bottomPanel, BorderLayout.SOUTH);

        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }
}