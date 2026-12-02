package org.example;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.io.File;
import java.util.*;
import java.util.List;
import java.util.logging.Logger;

/**
 *
 * 未チェックイン部屋設定ダイアログ
 * 状態「1」（未チェックイン）の部屋に対して、状態（2/3）とエコ清掃フラグを設定する
 * 未設定（状態1のまま）の部屋は清掃対象外として扱われる
 */
public class PendingRoomSelectionDialog extends JDialog {
    private static final Logger LOGGER = Logger.getLogger(PendingRoomSelectionDialog.class.getName());

    private JTable roomTable;
    private DefaultTableModel tableModel;
    private Map<String, PendingRoomInfo> pendingRoomData;
    // ★部屋番号変更: 変更先候補となる未販売（状態0・故障でない）部屋。部屋番号 → 部屋タイプコード（CSVの生コード）
    private final Map<String, String> unsoldRoomTypeCodes = new LinkedHashMap<>();
    private boolean dialogResult = false;

    private static final int COL_CHANGED_TO = 6;

    /**
     * 未チェックイン部屋情報クラス
     */
    public static class PendingRoomInfo {
        public final String roomNumber;
        public final String roomType;
        public final int floor;
        public final String building;
        public final String rawTypeCode;  // CSVの部屋タイプコード（NS, ANS など）
        public String newStatus;   // "1"(未設定=清掃対象外) / "2"(チェックアウト) / "3"(連泊)
        public boolean isEco;      // エコ清掃フラグ
        public String changedTo;   // ★部屋番号変更: 変更先の部屋番号（変更なしは null）

        public PendingRoomInfo(String roomNumber, String roomType, int floor, String building) {
            this(roomNumber, roomType, floor, building, "");
        }

        public PendingRoomInfo(String roomNumber, String roomType, int floor, String building,
                               String rawTypeCode) {
            this.roomNumber = roomNumber;
            this.roomType = roomType;
            this.floor = floor;
            this.building = building;
            this.rawTypeCode = rawTypeCode == null ? "" : rawTypeCode;
            this.newStatus = "1";  // デフォルトは未変更
            this.isEco = false;
        }

        /** 部屋番号変更を反映した、実際に設定を適用する部屋番号 */
        public String getEffectiveRoomNumber() {
            return changedTo != null ? changedTo : roomNumber;
        }

        public String getStatusDisplay() {
            switch (newStatus) {
                case "2": return "チェックアウト";
                case "3": return "連泊";
                default:  return "未設定";
            }
        }

        @Override
        public String toString() {
            return roomNumber + " (" + roomType + ", " + floor + "階, " + building + ")";
        }
    }

    /**
     * コンストラクタ
     */
    public PendingRoomSelectionDialog(JFrame parent, File roomDataFile) {
        super(parent, "未チェックイン部屋設定", true);
        this.pendingRoomData = new LinkedHashMap<>();

        loadPendingRoomData(roomDataFile);
        restorePreviousSettings();
        initializeGUI();
        setSize(820, 480);
        setLocationRelativeTo(parent);
    }

    /**
     * CSVから状態「1」の部屋を読み込む
     */
    private void loadPendingRoomData(File file) {
        if (file == null) {
            LOGGER.warning("部屋データファイルが指定されていません");
            return;
        }

        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader(file, java.nio.charset.StandardCharsets.UTF_8))) {

            String line;
            int lineNumber = 0;

            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber <= 0) continue;

                String[] parts = line.split(",");
                if (parts.length < 7) continue;

                String roomNumber   = parts.length > 1 ? parts[1].trim() : "";
                String roomTypeCode = parts.length > 2 ? parts[2].trim() : "";
                String brokenStatus = parts.length > 5 ? parts[5].trim() : "";
                String roomStatus   = parts.length > 6 ? parts[6].trim() : "";

                // 故障部屋は対象外
                if ("1".equals(brokenStatus) || roomNumber.isEmpty()) continue;

                // ★部屋番号変更: 未販売（状態0）の部屋は変更先候補として記録
                if ("0".equals(roomStatus)) {
                    unsoldRoomTypeCodes.put(roomNumber, roomTypeCode);
                    continue;
                }

                // 状態「1」のみ対象
                if (!"1".equals(roomStatus)) continue;

                String roomType = determineRoomType(roomTypeCode);
                int floor       = extractFloor(roomNumber);
                String building = isAnnexRoom(roomNumber) ? "別館" : "本館";

                PendingRoomInfo info = new PendingRoomInfo(roomNumber, roomType, floor, building, roomTypeCode);
                pendingRoomData.put(roomNumber, info);

                LOGGER.info("未チェックイン部屋を検出: " + roomNumber + " (" + roomType + ", " + floor + "階, " + building + ")");
            }

            LOGGER.info("未チェックイン部屋データ読み込み完了: " + pendingRoomData.size() + "室");

        } catch (Exception e) {
            LOGGER.severe("未チェックイン部屋データの読み込みエラー: " + e.getMessage());
            JOptionPane.showMessageDialog(this,
                    "未チェックイン部屋データの読み込みに失敗しました: " + e.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * 前回の設定をSystemPropertyから復元する
     */
    private void restorePreviousSettings() {
        // ★部屋番号変更: 先に部屋番号変更を復元する（状態・エコは変更先の部屋番号で保存されているため）
        Map<String, PendingRoomInfo> byEffectiveNumber = new HashMap<>();
        Map<String, String> savedChanges = PendingRoomChangeStore.getChanges();
        for (PendingRoomInfo info : pendingRoomData.values()) {
            String to = savedChanges.get(info.roomNumber);
            if (to != null && isValidChangeTarget(info, to)) {
                info.changedTo = to;
            }
            byEffectiveNumber.put(info.getEffectiveRoomNumber(), info);
        }

        String savedSettings = System.getProperty("pendingRoomSettings");
        if (savedSettings == null || savedSettings.trim().isEmpty()) return;

        for (String entry : savedSettings.split(",")) {
            String[] tokens = entry.split(":");
            if (tokens.length < 3) continue;
            String roomNumber = tokens[0].trim();
            String status     = tokens[1].trim();
            boolean eco       = Boolean.parseBoolean(tokens[2].trim());

            PendingRoomInfo info = byEffectiveNumber.get(roomNumber);
            if (info != null) {
                // 廃止された状態「4」（清掃要）が保存されていた場合は未設定に戻す
                info.newStatus = ("2".equals(status) || "3".equals(status)) ? status : "1";
                info.isEco     = eco;
            }
        }
    }

    /**
     * GUI初期化
     */
    private void initializeGUI() {
        setLayout(new BorderLayout());

        // 上部説明パネル
        JPanel infoPanel = new JPanel(new BorderLayout());
        infoPanel.setBorder(BorderFactory.createTitledBorder("未チェックイン部屋設定"));

        JLabel infoLabel = new JLabel("<html><div style='padding:10px;'>" +
                "未チェックインの部屋の状態を設定できます。<br>" +
                "<b>未設定のままの部屋は清掃対象外（清掃しない）となります。</b><br>" +
                "部屋を選んで「部屋番号を変更」を押すと、禁煙/喫煙と部屋タイプが同じ未販売の部屋へ変更できます。<br>" +
                "未チェックイン部屋数: " + pendingRoomData.size() + "室" +
                "</div></html>");
        infoPanel.add(infoLabel, BorderLayout.CENTER);
        add(infoPanel, BorderLayout.NORTH);

        // 中央テーブル
        createRoomTable();
        JScrollPane scrollPane = new JScrollPane(roomTable);
        add(scrollPane, BorderLayout.CENTER);

        // 下部ボタン
        JPanel buttonPanel = new JPanel(new FlowLayout());

        JButton changeRoomButton = new JButton("部屋番号を変更...");
        changeRoomButton.addActionListener(e -> changeSelectedRoomNumber());
        buttonPanel.add(changeRoomButton);

        JButton cancelChangeButton = new JButton("部屋番号変更を取消");
        cancelChangeButton.addActionListener(e -> cancelSelectedRoomChange());
        buttonPanel.add(cancelChangeButton);

        buttonPanel.add(Box.createHorizontalStrut(20));

        JButton clearAllButton = new JButton("全て未設定に戻す");
        clearAllButton.addActionListener(e -> clearAllSettings());
        buttonPanel.add(clearAllButton);

        buttonPanel.add(Box.createHorizontalStrut(20));

        JButton okButton = new JButton("設定完了");
        okButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        okButton.addActionListener(this::onOkClicked);
        buttonPanel.add(okButton);

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> dispose());
        buttonPanel.add(cancelButton);

        add(buttonPanel, BorderLayout.SOUTH);

        if (pendingRoomData.isEmpty()) {
            JLabel noDataLabel = new JLabel("未チェックインの部屋はありません", JLabel.CENTER);
            noDataLabel.setFont(new Font("MS Gothic", Font.PLAIN, 16));
            add(noDataLabel, BorderLayout.CENTER);
            okButton.setText("閉じる");
            changeRoomButton.setEnabled(false);
            cancelChangeButton.setEnabled(false);
        }
    }

    /**
     * 部屋テーブルの作成
     */
    private void createRoomTable() {
        String[] columnNames = {"部屋番号", "部屋タイプ", "階", "建物", "設定する状態", "エコ清掃", "変更後の部屋番号"};

        tableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public Class<?> getColumnClass(int col) {
                if (col == 4) return String.class;   // JComboBox用
                if (col == 5) return Boolean.class;  // チェックボックス用
                return String.class;
            }

            @Override
            public boolean isCellEditable(int row, int col) {
                return col == 4 || col == 5;
            }
        };

        // データ追加（部屋番号順）
        List<PendingRoomInfo> sorted = new ArrayList<>(pendingRoomData.values());
        sorted.sort(Comparator.comparing(r -> r.roomNumber));

        for (PendingRoomInfo info : sorted) {
            tableModel.addRow(new Object[]{
                    info.roomNumber,
                    info.rawTypeCode.isEmpty() ? info.roomType : info.rawTypeCode, // CSVの詳細コード（NS, ND など）を表示
                    info.floor + "階",
                    info.building,
                    info.getStatusDisplay(),
                    info.isEco,
                    info.changedTo != null ? info.changedTo : ""
            });
        }

        roomTable = new JTable(tableModel);
        roomTable.setRowHeight(26);
        roomTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);

        // 状態列: JComboBox
        JComboBox<String> statusCombo = new JComboBox<>(
                new String[]{"未設定", "チェックアウト", "連泊"});
        roomTable.getColumnModel().getColumn(4).setCellEditor(
                new DefaultCellEditor(statusCombo));

        // エコ清掃列: チェックボックス
        roomTable.getColumnModel().getColumn(5).setCellRenderer(new TableCellRenderer() {
            private final JCheckBox cb = new JCheckBox();
            @Override
            public Component getTableCellRendererComponent(JTable t, Object v,
                                                           boolean sel, boolean focus, int row, int col) {
                cb.setSelected(v != null && (Boolean) v);
                cb.setHorizontalAlignment(JLabel.CENTER);
                cb.setBackground(sel ? t.getSelectionBackground() : t.getBackground());
                cb.setOpaque(true);
                return cb;
            }
        });

        // 列幅
        roomTable.getColumnModel().getColumn(0).setPreferredWidth(90);
        roomTable.getColumnModel().getColumn(1).setPreferredWidth(80);
        roomTable.getColumnModel().getColumn(2).setPreferredWidth(60);
        roomTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        roomTable.getColumnModel().getColumn(4).setPreferredWidth(140);
        roomTable.getColumnModel().getColumn(5).setPreferredWidth(80);
        roomTable.getColumnModel().getColumn(COL_CHANGED_TO).setPreferredWidth(120);

        // テーブル変更をpendingRoomDataに反映
        tableModel.addTableModelListener(e -> {
            int row = e.getFirstRow();
            int col = e.getColumn();
            if (row < 0) return;

            String roomNumber = (String) tableModel.getValueAt(row, 0);
            PendingRoomInfo info = pendingRoomData.get(roomNumber);
            if (info == null) return;

            if (col == 4) {
                String display = (String) tableModel.getValueAt(row, 4);
                info.newStatus = displayToStatus(display);
            } else if (col == 5) {
                info.isEco = (Boolean) tableModel.getValueAt(row, 5);
            }
        });
    }

    /**
     * 表示文字列→状態コード変換
     */
    private String displayToStatus(String display) {
        switch (display) {
            case "チェックアウト": return "2";
            case "連泊":          return "3";
            default:              return "1";
        }
    }

    /**
     * ★部屋番号変更: 変更先として有効か判定する。
     * 条件: 未販売（状態0・故障でない）、禁煙/喫煙の区分が同じ、部屋タイプ（S/D/T/FD）が同じ、
     *       他の未チェックイン部屋の変更先になっていない、ウォークイン清掃対象として選択されていない
     */
    private boolean isValidChangeTarget(PendingRoomInfo info, String targetRoomNumber) {
        String targetCode = unsoldRoomTypeCodes.get(targetRoomNumber);
        if (targetCode == null) return false;
        // 本館→別館は可、別館→本館は不可（別館の部屋は別館内でのみ変更できる）
        if (isAnnexRoom(info.roomNumber) && !isAnnexRoom(targetRoomNumber)) return false;
        if (!determineRoomType(targetCode).equals(info.roomType)) return false;
        if (!PendingRoomChangeStore.smokingClass(targetCode)
                .equals(PendingRoomChangeStore.smokingClass(info.rawTypeCode))) return false;
        for (PendingRoomInfo other : pendingRoomData.values()) {
            if (other != info && targetRoomNumber.equals(other.changedTo)) return false;
        }
        return !getWalkInSelectedRooms().contains(targetRoomNumber);
    }

    /** 「故障部屋・ウォークイン清掃設定」で清掃対象に追加済みの部屋番号 */
    private Set<String> getWalkInSelectedRooms() {
        Set<String> selected = new HashSet<>();
        String saved = System.getProperty("selectedBrokenRooms");
        if (saved == null) return selected;
        for (String roomNumber : saved.split(",")) {
            if (!roomNumber.trim().isEmpty()) selected.add(roomNumber.trim());
        }
        return selected;
    }

    private int findRow(String roomNumber) {
        for (int row = 0; row < tableModel.getRowCount(); row++) {
            if (roomNumber.equals(tableModel.getValueAt(row, 0))) return row;
        }
        return -1;
    }

    private PendingRoomInfo getSelectedRoomInfo() {
        if (roomTable == null) return null;
        if (roomTable.isEditing()) {
            roomTable.getCellEditor().stopCellEditing();
        }
        int row = roomTable.getSelectedRow();
        if (row < 0) {
            JOptionPane.showMessageDialog(this,
                    "部屋番号を変更する部屋を一覧から選択してください。",
                    "部屋番号変更", JOptionPane.INFORMATION_MESSAGE);
            return null;
        }
        return pendingRoomData.get((String) tableModel.getValueAt(row, 0));
    }

    /**
     * ★部屋番号変更: 選択中の未チェックイン部屋を、条件に合う未販売の部屋へ変更する
     */
    private void changeSelectedRoomNumber() {
        PendingRoomInfo info = getSelectedRoomInfo();
        if (info == null) return;

        String smoking = PendingRoomChangeStore.smokingClass(info.rawTypeCode);

        List<String> candidates = new ArrayList<>();
        for (String roomNumber : unsoldRoomTypeCodes.keySet()) {
            if (isValidChangeTarget(info, roomNumber)) candidates.add(roomNumber);
        }
        candidates.sort(Comparator
                .comparingInt((String r) -> isAnnexRoom(r) ? 1 : 0)
                .thenComparing(Comparator.naturalOrder()));

        if (candidates.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    info.roomNumber + "（" + smoking + "・" + info.roomType + "）から変更できる未販売の部屋がありません。",
                    "部屋番号変更", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        DefaultListModel<String> listModel = new DefaultListModel<>();
        for (String roomNumber : candidates) {
            listModel.addElement(roomNumber + "　" + unsoldRoomTypeCodes.get(roomNumber)
                    + "　" + extractFloor(roomNumber) + "階　" + (isAnnexRoom(roomNumber) ? "別館" : "本館"));
        }
        JList<String> candidateList = new JList<>(listModel);
        candidateList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        candidateList.setVisibleRowCount(Math.min(12, candidates.size()));
        if (info.changedTo != null) {
            candidateList.setSelectedIndex(candidates.indexOf(info.changedTo));
            candidateList.ensureIndexIsVisible(candidateList.getSelectedIndex());
        }

        JPanel panel = new JPanel(new BorderLayout(0, 8));
        panel.add(new JLabel("<html>" + info.roomNumber + "（" + info.rawTypeCode + "・" + smoking + "・"
                + info.roomType + "）の変更先を選択してください。<br>"
                + "候補: " + smoking + "・" + info.roomType + " の未販売部屋 " + candidates.size() + "室</html>"),
                BorderLayout.NORTH);
        panel.add(new JScrollPane(candidateList), BorderLayout.CENTER);

        int result = JOptionPane.showConfirmDialog(this, panel, "部屋番号変更",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION || candidateList.getSelectedIndex() < 0) return;

        info.changedTo = candidates.get(candidateList.getSelectedIndex());
        tableModel.setValueAt(info.changedTo, findRow(info.roomNumber), COL_CHANGED_TO);
    }

    /**
     * ★部屋番号変更: 選択中の部屋の部屋番号変更を取り消す
     */
    private void cancelSelectedRoomChange() {
        PendingRoomInfo info = getSelectedRoomInfo();
        if (info == null || info.changedTo == null) return;
        info.changedTo = null;
        tableModel.setValueAt("", findRow(info.roomNumber), COL_CHANGED_TO);
    }

    /**
     * 全設定を未設定に戻す（部屋番号変更も取り消す）
     */
    private void clearAllSettings() {
        for (int row = 0; row < tableModel.getRowCount(); row++) {
            tableModel.setValueAt("未設定", row, 4);
            tableModel.setValueAt(false,     row, 5);
            tableModel.setValueAt("",        row, COL_CHANGED_TO);
        }
        pendingRoomData.values().forEach(info -> {
            info.newStatus = "1";
            info.isEco     = false;
            info.changedTo = null;
        });
    }

    /**
     * OKボタン
     */
    private void onOkClicked(ActionEvent e) {
        // 編集中のセルを確定
        if (roomTable.isEditing()) {
            roomTable.getCellEditor().stopCellEditing();
        }

        // 未設定（清掃対象外）のままエコ清掃だけ指定されている部屋は矛盾するため警告
        List<String> ecoWithoutStatus = new ArrayList<>();
        for (PendingRoomInfo info : pendingRoomData.values()) {
            if ("1".equals(info.newStatus) && info.isEco) {
                ecoWithoutStatus.add(info.roomNumber);
            }
        }
        if (!ecoWithoutStatus.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "以下の部屋は状態が未設定（清掃対象外）のためエコ清掃を設定できません。\n" +
                    "状態（チェックアウト/連泊）を設定するか、エコ清掃のチェックを外してください。\n\n" +
                    String.join(", ", ecoWithoutStatus),
                    "設定エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        dialogResult = true;

        // 設定内容をSystemPropertyに保存（形式: roomNumber:status:eco,…）
        // ★部屋番号変更: 部屋番号を変更した部屋は、変更先の部屋番号で保存する
        StringBuilder sb = new StringBuilder();
        Map<String, String> changes = new LinkedHashMap<>();
        for (PendingRoomInfo info : pendingRoomData.values()) {
            if (sb.length() > 0) sb.append(",");
            sb.append(info.getEffectiveRoomNumber()).append(":").append(info.newStatus)
                    .append(":").append(info.isEco);
            if (info.changedTo != null) {
                changes.put(info.roomNumber, info.changedTo);
            }
        }
        System.setProperty("pendingRoomSettings", sb.toString());
        PendingRoomChangeStore.save(changes);

        LOGGER.info("未チェックイン部屋設定完了:");
        pendingRoomData.values().stream()
                .filter(info -> !"1".equals(info.newStatus) || info.isEco || info.changedTo != null)
                .forEach(info -> LOGGER.info("  " + info.roomNumber
                        + (info.changedTo != null ? " → 部屋番号変更:" + info.changedTo : "")
                        + " → 状態:" + info.getStatusDisplay()
                        + (info.isEco ? ", エコ清掃" : "")));

        dispose();
    }

    public boolean getDialogResult() { return dialogResult; }

    public Map<String, PendingRoomInfo> getPendingRoomData() {
        return new HashMap<>(pendingRoomData);
    }

    // ユーティリティメソッド（FileProcessorから複製）
    private String determineRoomType(String code) {
        if (code.equals("S") || code.equals("NS") || code.equals("ANS")
                || code.equals("ABF") || code.equals("AKS") || code.equals("ZS")) return "S";
        if (code.equals("D") || code.equals("ND") || code.equals("AND") || code.equals("ZD")) return "D";
        if (code.equals("T") || code.equals("NT") || code.equals("ANT")
                || code.equals("ADT") || code.equals("ZT")) return "T";
        if (code.equals("FD") || code.equals("NFD")) return "FD";
        return code;
    }

    private int extractFloor(String roomNumber) {
        try {
            String n = roomNumber.replaceAll("[^0-9]", "");
            if (n.length() == 3) return Integer.parseInt(n.substring(0, 1));
            if (n.length() == 4 && n.startsWith("10")) return 10;
            if (n.length() == 4) return Integer.parseInt(n.substring(0, 2));
        } catch (Exception ignored) {}
        return 0;
    }

    private boolean isAnnexRoom(String roomNumber) {
        String n = roomNumber.replaceAll("[^0-9]", "");
        if (n.length() == 3) return false;
        if (n.length() == 4 && n.startsWith("10")) return false;
        if (n.length() == 4) {
            try { return Integer.parseInt(n.substring(0, 2)) >= 22; }
            catch (NumberFormatException ignored) {}
        }
        return false;
    }
}