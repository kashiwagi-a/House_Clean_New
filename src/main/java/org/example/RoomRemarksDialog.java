package org.example;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.io.File;
import java.util.*;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * ★備考共有: メイン画面用の備考設定ダイアログ
 * 部屋データCSVの全部屋を一覧し、備考を自由入力する。
 * 入力内容は {@link RoomRemarksStore} に保存され、調整画面の「備考設定」と共有される
 * （ここで入力した備考は調整画面にも出て、調整画面で直した備考はここにも出る）。
 */
public class RoomRemarksDialog extends JDialog {
    private static final Logger LOGGER = Logger.getLogger(RoomRemarksDialog.class.getName());

    private static final int COL_BUILDING = 0;
    private static final int COL_ROOM = 1;
    private static final int COL_REMARK = 4;

    private JTable roomTable;
    private DefaultTableModel tableModel;
    private TableRowSorter<DefaultTableModel> rowSorter;
    private JTextField filterField;
    private JCheckBox remarkOnlyCheckBox;
    private final List<RoomInfo> rooms = new ArrayList<>();
    private boolean dialogResult = false;
    // 「故障部屋・ウォークイン清掃設定」で清掃対象に追加済みの部屋番号（未販売でも一覧に残す）
    private final java.util.Set<String> cleaningAddedRooms = new java.util.HashSet<>();

    /**
     * 備考入力対象の部屋情報
     */
    private static class RoomInfo {
        final String roomNumber;
        final String roomType;
        final String building;
        final String statusDisplay;

        RoomInfo(String roomNumber, String roomType, String building, String statusDisplay) {
            this.roomNumber = roomNumber;
            this.roomType = roomType;
            this.building = building;
            this.statusDisplay = statusDisplay;
        }
    }

    public RoomRemarksDialog(JFrame parent, File roomDataFile) {
        this(parent, roomDataFile, null);
    }

    /**
     * @param cleaningAddedRooms 「故障部屋・ウォークイン清掃設定」で清掃対象に追加済みの部屋番号。
     *                           未販売の部屋でも、ここに含まれていれば一覧に表示する。
     */
    public RoomRemarksDialog(JFrame parent, File roomDataFile, java.util.Set<String> cleaningAddedRooms) {
        super(parent, "備考設定", true);
        if (cleaningAddedRooms != null) {
            this.cleaningAddedRooms.addAll(cleaningAddedRooms);
        }

        loadRoomData(roomDataFile);
        // レイトアウト設定済みの部屋は「〇〇以降清掃」が入った状態で表示する
        RoomRemarksStore.syncLateOutFromProperty();
        initializeGUI();
        setSize(720, 560);
        setLocationRelativeTo(parent);
    }

    /**
     * CSVから部屋を読み込む（清掃対象かどうかは問わない。故障部屋も備考を入れられる。未販売の部屋は除外）
     */
    private void loadRoomData(File file) {
        if (file == null) {
            LOGGER.warning("部屋データファイルが指定されていません");
            return;
        }

        Map<String, String> pendingOverrides = getPendingStatusOverrides();
        Map<String, RoomInfo> byRoomNumber = new LinkedHashMap<>();

        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader(file, java.nio.charset.StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(",");
                if (parts.length < 7) continue;

                String roomNumber   = parts[1].trim();
                String roomTypeCode = parts[2].trim();
                String brokenStatus = parts[5].trim();
                String roomStatus   = parts[6].trim();
                // ★部屋番号変更: 未チェックイン設定の部屋番号変更（変更元=未販売／変更先=未チェックイン）を反映
                roomStatus = PendingRoomChangeStore.effectiveStatus(roomNumber, roomStatus);

                // 見出し行などを除くため、数字を含む部屋番号のみ対象とする
                if (roomNumber.isEmpty() || !roomNumber.matches(".*\\d.*")) continue;

                // 未チェックイン設定で状態が変更されていれば上書き後の状態で表示
                if ("1".equals(roomStatus) && pendingOverrides.containsKey(roomNumber)) {
                    roomStatus = pendingOverrides.get(roomNumber);
                }

                // 未販売（状態0）の部屋は備考設定の対象外
                // （故障部屋は故障優先で残す。清掃対象に追加済みのウォークイン部屋も残す）
                boolean unsoldOnly = "0".equals(roomStatus) && !"1".equals(brokenStatus);
                boolean addedForCleaning = cleaningAddedRooms.contains(roomNumber);
                if (unsoldOnly && !addedForCleaning) {
                    byRoomNumber.remove(roomNumber);
                    continue;
                }

                String statusDisplay = getStatusDisplay(roomStatus);
                if ("1".equals(brokenStatus)) {
                    statusDisplay = statusDisplay.isEmpty() ? "故障" : "故障／" + statusDisplay;
                }
                if (unsoldOnly) {
                    statusDisplay = "ウォークイン";
                } else if (addedForCleaning && "1".equals(brokenStatus)) {
                    statusDisplay += "（清掃対象）";
                }

                byRoomNumber.put(roomNumber, new RoomInfo(
                        roomNumber,
                        roomTypeCode, // CSVの詳細コード（NS, ND, ANS など）をそのまま表示
                        isAnnexRoom(roomNumber) ? "別館" : "本館",
                        statusDisplay));
            }

            rooms.addAll(byRoomNumber.values());
            // 本館→別館、部屋番号順（数値）
            rooms.sort(Comparator
                    .comparingInt((RoomInfo r) -> "本館".equals(r.building) ? 0 : 1)
                    .thenComparingInt(r -> roomNumberSortKey(r.roomNumber))
                    .thenComparing(r -> r.roomNumber));

            LOGGER.info("備考設定対象の部屋データ読み込み完了: " + rooms.size() + "室");

        } catch (Exception e) {
            LOGGER.severe("備考設定用の部屋データ読み込みエラー: " + e.getMessage());
            JOptionPane.showMessageDialog(this,
                    "部屋データの読み込みに失敗しました: " + e.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * 未チェックイン設定（pendingRoomSettings）の状態上書きを取得
     * （LateOutRoomSelectionDialogと同じパターン）
     */
    private Map<String, String> getPendingStatusOverrides() {
        Map<String, String> overrides = new HashMap<>();
        String savedSettings = System.getProperty("pendingRoomSettings");
        if (savedSettings == null || savedSettings.trim().isEmpty()) return overrides;

        for (String entry : savedSettings.split(",")) {
            String[] tokens = entry.split(":");
            if (tokens.length < 2) continue;
            String roomNumber = tokens[0].trim();
            String status     = tokens[1].trim();
            if (!roomNumber.isEmpty() && ("2".equals(status) || "3".equals(status))) {
                overrides.put(roomNumber, status);
            }
        }
        return overrides;
    }

    private void initializeGUI() {
        setLayout(new BorderLayout());

        // 上部: 説明と絞り込み
        JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.setBorder(BorderFactory.createTitledBorder("備考設定"));

        JLabel infoLabel = new JLabel("<html><div style='padding:6px 10px;'>" +
                "備考を入力してください（空欄にすると備考を削除します）。<br>" +
                "ここで入力した備考は、調整画面の「備考設定」と清掃指示書に引き継がれます。<br>" +
                "レイトアウト設定をした部屋には「〇〇以降清掃」が自動で入ります。" +
                "</div></html>");
        topPanel.add(infoLabel, BorderLayout.CENTER);

        JPanel filterPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        filterPanel.add(new JLabel("部屋番号で絞り込み:"));
        filterField = new JTextField(8);
        filterPanel.add(filterField);
        remarkOnlyCheckBox = new JCheckBox("備考のある部屋のみ");
        filterPanel.add(remarkOnlyCheckBox);
        topPanel.add(filterPanel, BorderLayout.SOUTH);
        add(topPanel, BorderLayout.NORTH);

        // 中央: テーブル
        createRoomTable();
        add(new JScrollPane(roomTable), BorderLayout.CENTER);

        filterField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { applyFilter(); }
            @Override public void removeUpdate(DocumentEvent e) { applyFilter(); }
            @Override public void changedUpdate(DocumentEvent e) { applyFilter(); }
        });
        remarkOnlyCheckBox.addActionListener(e -> applyFilter());

        // 下部: ボタン
        JPanel buttonPanel = new JPanel(new FlowLayout());

        JButton okButton = new JButton("設定完了");
        okButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        okButton.addActionListener(this::onOkClicked);
        buttonPanel.add(okButton);

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> dispose());
        buttonPanel.add(cancelButton);

        add(buttonPanel, BorderLayout.SOUTH);
    }

    private void createRoomTable() {
        String[] columnNames = {"建物", "部屋番号", "部屋タイプ", "状態", "備考"};

        tableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public Class<?> getColumnClass(int col) {
                return String.class;
            }

            @Override
            public boolean isCellEditable(int row, int col) {
                return col == COL_REMARK;  // 備考列のみ編集可能
            }
        };

        Map<String, String> remarks = RoomRemarksStore.remarks();
        for (RoomInfo info : rooms) {
            tableModel.addRow(new Object[]{
                    info.building,
                    info.roomNumber,
                    info.roomType,
                    info.statusDisplay,
                    remarks.getOrDefault(info.roomNumber, "")
            });
        }

        roomTable = new JTable(tableModel);
        roomTable.setRowHeight(26);
        roomTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // フォーカスが外れたら編集内容を確定する（絞り込み操作・ボタン押下時の入力漏れ防止）
        roomTable.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        roomTable.getTableHeader().setReorderingAllowed(false);

        // 絞り込み専用（列見出しクリックでの並べ替えは行わない）
        rowSorter = new TableRowSorter<>(tableModel);
        for (int col = 0; col < columnNames.length; col++) {
            rowSorter.setSortable(col, false);
        }
        roomTable.setRowSorter(rowSorter);

        roomTable.getColumnModel().getColumn(COL_BUILDING).setPreferredWidth(60);
        roomTable.getColumnModel().getColumn(COL_ROOM).setPreferredWidth(80);
        roomTable.getColumnModel().getColumn(2).setPreferredWidth(80);
        roomTable.getColumnModel().getColumn(3).setPreferredWidth(130);
        roomTable.getColumnModel().getColumn(COL_REMARK).setPreferredWidth(330);
    }

    /**
     * 部屋番号・「備考のある部屋のみ」で表示行を絞り込む（入力済みの備考は非表示の行も保持される）
     */
    private void applyFilter() {
        if (roomTable.isEditing()) {
            roomTable.getCellEditor().stopCellEditing();
        }

        String text = filterField.getText().trim();
        boolean remarkOnly = remarkOnlyCheckBox.isSelected();
        List<RowFilter<DefaultTableModel, Integer>> filters = new ArrayList<>();
        if (!text.isEmpty()) {
            filters.add(RowFilter.regexFilter(Pattern.quote(text), COL_ROOM));
        }
        if (remarkOnly) {
            filters.add(RowFilter.regexFilter("\\S", COL_REMARK));
        }
        rowSorter.setRowFilter(filters.isEmpty() ? null : RowFilter.andFilter(filters));
    }

    private void onOkClicked(ActionEvent e) {
        // 編集中のセルを確定
        if (roomTable.isEditing()) {
            roomTable.getCellEditor().stopCellEditing();
        }

        // 絞り込みで隠れている行も含め、全行を共有の備考へ反映
        for (int row = 0; row < tableModel.getRowCount(); row++) {
            String roomNumber = (String) tableModel.getValueAt(row, COL_ROOM);
            Object value = tableModel.getValueAt(row, COL_REMARK);
            RoomRemarksStore.set(roomNumber, value != null ? value.toString() : "");
        }

        dialogResult = true;
        LOGGER.info("備考設定完了: " + RoomRemarksStore.count() + "件");
        dispose();
    }

    public boolean getDialogResult() { return dialogResult; }

    private String getStatusDisplay(String roomStatus) {
        switch (roomStatus) {
            case "0": return "未販売";
            case "1": return "未チェックイン";
            case "2": return "チェックアウト";
            case "3": return "連泊";
            default:  return roomStatus;
        }
    }

    /** 部屋番号の数値ソートキー（数値化できない場合は最後尾） */
    private int roomNumberSortKey(String roomNumber) {
        try {
            return Integer.parseInt(roomNumber.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ex) {
            return Integer.MAX_VALUE;
        }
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
