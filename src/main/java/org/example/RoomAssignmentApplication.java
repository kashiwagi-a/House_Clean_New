package org.example;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.io.File;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.Date;
import java.util.Calendar;
import java.util.stream.Collectors;

/**
 * ホテル清掃管理システム - メインアプリケーション
 * 大浴場清掃スタッフ手動選択機能付き
 * ★修正: 制限値入力エラー修正版 + 通常清掃部屋割り振り機能追加
 * ★データベース対応版
 * ★★ECO部屋数認識修正版
 */
public class RoomAssignmentApplication extends JFrame {
    private static final Logger LOGGER = Logger.getLogger(RoomAssignmentApplication.class.getName());

    private JFrame parentFrame;
    private JTextArea logArea;
    private JButton selectRoomFileButton;
    private JButton selectShiftFileButton;
    private JButton selectEcoDataButton;
    private JButton openEcoAppButton;
    private JButton selectDateButton;
    private JButton brokenRoomSettingsButton;
    private JButton pendingRoomSettingsButton;
    private JButton excludedRoomSettingsButton;  // ★残し部屋(事前設定): 残し部屋設定ボタン
    private JButton lateOutSettingsButton;  // ★レイトアウト: レイトアウト設定ボタン
    private JButton remarksSettingsButton;  // ★備考共有: 備考設定ボタン（調整画面の備考と共有）
    private JButton processButton;
    private JButton viewResultsButton;

    private File selectedRoomFile;
    // ★CSV共有: 部屋データがエコDBに保存された部屋状態CSVから読み込まれたものか
    private boolean roomFileFromEcoDatabase = false;
    private static final String ROOM_FILE_BUTTON_DEFAULT_TEXT = "エコ管理で読み込むと自動で入ります（手動で選ぶ場合はクリック）";
    private File selectedShiftFile;
    private File selectedEcoDataFile;
    private LocalDate selectedDate;
    private ProcessingResult lastResult;

    // ★★追加: 階別の手動割り当て（任意機能）
    private Map<String, ManualFloorAssignmentDialog.StaffManual> lastManualLayout = null;
    // ★★追加: リネン庫対象階の前回選択（同一セッション内でダイアログ再表示時に復元する）
    private Set<Integer> lastLinenTargetFloors = null;
    private Map<Integer, ManualFloorAssignmentDialog.FloorInv> pendingManualInventory = new HashMap<>();

    // ★★必須清掃: 「必ず割り振る部屋・フロア」の前回選択（ダイアログ再表示時に復元する）
    //   フロアは内部キー（別館=実階+20）。部屋は個別指定分のみ（フロア展開前）。
    private Set<Integer> lastRequiredCleaningFloors = new HashSet<>();
    private Set<String> lastRequiredCleaningRooms = new HashSet<>();

    private Set<String> selectedBrokenRoomsForCleaning = new HashSet<>();

    // ★残し部屋(事前設定): メイン画面で選択された残し部屋（清掃対象から除外する部屋）
    private Set<String> preExcludedRooms = new HashSet<>();

    // ★★追加: 割り振り画面で「スタッフ選択に戻る」が押されたか
    private boolean distributionBackRequested = false;

    /**
     * ★拡張: ポイント制限管理用データ構造(大浴場清掃フラグ追加)
     */
    public static class StaffPointConstraint {
        public final String staffId;
        public final String staffName;
        public final ConstraintType constraintType;
        public final BuildingAssignment buildingAssignment;
        public final double upperLimit;
        public final double lowerMinLimit;
        public final double lowerMaxLimit;
        public final boolean isBathCleaningStaff;
        // ★追加: 備品発注担当フラグ（大浴場清掃とは排他）
        public final boolean isSuppliesOrderStaff;

        public StaffPointConstraint(String staffId, String staffName,
                                    ConstraintType constraintType,
                                    BuildingAssignment buildingAssignment,
                                    double upperLimit, double lowerMinLimit, double lowerMaxLimit,
                                    boolean isBathCleaningStaff) {
            this(staffId, staffName, constraintType, buildingAssignment,
                    upperLimit, lowerMinLimit, lowerMaxLimit, isBathCleaningStaff, false);
        }

        // ★追加: 備品発注フラグ付きコンストラクタ（マスター）
        public StaffPointConstraint(String staffId, String staffName,
                                    ConstraintType constraintType,
                                    BuildingAssignment buildingAssignment,
                                    double upperLimit, double lowerMinLimit, double lowerMaxLimit,
                                    boolean isBathCleaningStaff,
                                    boolean isSuppliesOrderStaff) {
            this.staffId = staffId;
            this.staffName = staffName;
            this.constraintType = constraintType;
            this.buildingAssignment = buildingAssignment;
            this.upperLimit = upperLimit;
            this.lowerMinLimit = lowerMinLimit;
            this.lowerMaxLimit = lowerMaxLimit;
            this.isBathCleaningStaff = isBathCleaningStaff;
            this.isSuppliesOrderStaff = isSuppliesOrderStaff;
        }

        public StaffPointConstraint(String staffId, String staffName,
                                    ConstraintType constraintType,
                                    BuildingAssignment buildingAssignment,
                                    double upperLimit, double lowerMinLimit, double lowerMaxLimit) {
            this(staffId, staffName, constraintType, buildingAssignment,
                    upperLimit, lowerMinLimit, lowerMaxLimit, false, false);
        }

        public enum ConstraintType {
            NONE("制限なし"),
            UPPER_LIMIT("部屋数制限"),
            LOWER_RANGE("リライアンス用");

            public final String displayName;
            ConstraintType(String displayName) {
                this.displayName = displayName;
            }
        }

        public enum BuildingAssignment {
            BOTH("両方"),
            MAIN_ONLY("本館のみ"),
            ANNEX_ONLY("別館のみ");

            public final String displayName;
            BuildingAssignment(String displayName) {
                this.displayName = displayName;
            }
        }

        public String getConstraintDisplay() {
            switch (constraintType) {
                case UPPER_LIMIT:
                    return String.format("上限%.1fP", upperLimit);
                case LOWER_RANGE:
                    return String.format("下限%.1f〜%.1fP", lowerMinLimit, lowerMaxLimit);
                default:
                    return "制限なし";
            }
        }

        public String getBathCleaningDisplay() {
            return isBathCleaningStaff ? "担当" : "";
        }

        // ★追加: 備品発注担当の表示
        public String getSuppliesOrderDisplay() {
            return isSuppliesOrderStaff ? "担当" : "";
        }
    }

    public static class ProcessingResult {
        public final FileProcessor.CleaningData cleaningDataObj;
        public final AdaptiveRoomOptimizer.OptimizationResult optimizationResult;
        public final Map<String, List<FileProcessor.Room>> detailedRoomAssignments;

        // ★追加: 複数解対応
        public final AdaptiveRoomOptimizer.MultiOptimizationResult multiOptimizationResult;
        public final int totalSolutionCount;
        private int currentSolutionIndex;

        // 従来のコンストラクタ（単一解用）
        public ProcessingResult(FileProcessor.CleaningData cleaningData,
                                AdaptiveRoomOptimizer.OptimizationResult optimizationResult,
                                Map<String, List<FileProcessor.Room>> detailedAssignments) {
            this.cleaningDataObj = cleaningData;
            this.optimizationResult = optimizationResult;
            this.detailedRoomAssignments = detailedAssignments;
            this.multiOptimizationResult = null;
            this.totalSolutionCount = 1;
            this.currentSolutionIndex = 0;
        }

        // ★追加: 複数解用コンストラクタ
        public ProcessingResult(FileProcessor.CleaningData cleaningData,
                                AdaptiveRoomOptimizer.MultiOptimizationResult multiResult,
                                Map<String, List<FileProcessor.Room>> detailedAssignments) {
            this.cleaningDataObj = cleaningData;
            this.multiOptimizationResult = multiResult;
            this.optimizationResult = multiResult.toSingleResult(); // 従来互換用
            this.detailedRoomAssignments = detailedAssignments;
            this.totalSolutionCount = multiResult.totalSolutionCount;
            this.currentSolutionIndex = 0;
        }

        /**
         * ★追加: 複数解があるかどうか
         */
        public boolean hasMultipleSolutions() {
            return multiOptimizationResult != null && totalSolutionCount > 1;
        }

        /**
         * ★追加: 現在の解のインデックスを取得
         */
        public int getCurrentSolutionIndex() {
            return currentSolutionIndex;
        }

        /**
         * ★追加: 現在の解のインデックスを設定
         */
        public void setCurrentSolutionIndex(int index) {
            if (index >= 0 && index < totalSolutionCount) {
                this.currentSolutionIndex = index;
            }
        }

        /**
         * ★追加: 指定インデックスの解を取得
         */
        public AdaptiveRoomOptimizer.OptimizationResult getOptimizationResult(int index) {
            if (multiOptimizationResult != null) {
                return multiOptimizationResult.toSingleResult(index);
            }
            return optimizationResult;
        }

        /**
         * ★追加: 現在選択中の解を取得
         */
        public AdaptiveRoomOptimizer.OptimizationResult getCurrentOptimizationResult() {
            return getOptimizationResult(currentSolutionIndex);
        }
    }

    public RoomAssignmentApplication() {
        this.parentFrame = this;
        initializeGUI();
    }

    private void initializeGUI() {
        setTitle("ホテル清掃管理システム - 部屋数制限機能付き");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout());
        // ★備考共有: 調整画面で備考を変更して戻ってきた時に、備考設定ボタンの件数表示を合わせる
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowActivated(java.awt.event.WindowEvent e) {
                updateRemarksButton();
            }
        });

        JPanel mainPanel = new JPanel(new BorderLayout());
        JPanel filePanel = createFileSelectionPanel();
        mainPanel.add(filePanel, BorderLayout.NORTH);

        logArea = new JTextArea(20, 60);
        logArea.setEditable(false);
        logArea.setFont(new Font("MS Gothic", Font.PLAIN, 12));
        JScrollPane logScrollPane = new JScrollPane(logArea);
        logScrollPane.setBorder(BorderFactory.createTitledBorder("処理ログ"));
        mainPanel.add(logScrollPane, BorderLayout.CENTER);

        JPanel buttonPanel = createButtonPanel();
        mainPanel.add(buttonPanel, BorderLayout.SOUTH);

        add(mainPanel);

        updateButtonStates();
        setSize(880, 700);  // ★備考共有: 設定ボタンが5個になったため幅を広げる（800では折り返して隠れる）
        setLocationRelativeTo(null);

        appendLog("ホテル清掃管理システムを開始しました。");
        appendLog("部屋数制限機能が有効です。");

        autoSelectEcoDatabase();
    }

    /**
     * ★CSV共有: データフォルダー（無ければ作業フォルダー）に hotel_cleaning.db があれば
     * エコデータとして自動選択し、Eco側で読み込んだ部屋状態CSVも取り込む。
     */
    private void autoSelectEcoDatabase() {
        File dbFile = findDefaultEcoDatabase();
        if (dbFile == null) {
            return;
        }
        selectedEcoDataFile = dbFile;
        selectEcoDataButton.setText(dbFile.getName());
        appendLog("エコ清掃データベースを自動選択しました: " + dbFile.getAbsolutePath());
        loadRoomFileFromEcoDatabase(false, false);
        updateButtonStates();
    }

    private JPanel createFileSelectionPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        panel.setBorder(BorderFactory.createTitledBorder("ファイル選択"));

        gbc.insets = new Insets(5, 5, 5, 5);
        gbc.anchor = GridBagConstraints.WEST;

        // ★エコ管理起動: 毎回最初に行う操作なので最上段に置く。
        // EcoRoomClean を開き、閉じたらそこで読み込んだ部屋状態CSVを部屋データとして使う
        gbc.gridx = 0; gbc.gridy = 0;
        panel.add(new JLabel("エコ管理:"), gbc);

        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        openEcoAppButton = new JButton("エコ管理を開く");
        openEcoAppButton.setFont(openEcoAppButton.getFont().deriveFont(Font.BOLD));
        openEcoAppButton.setToolTipText("エコ管理（EcoRoomClean）を起動します。閉じると、そこで読み込んだCSVを部屋データとして使用します");
        openEcoAppButton.addActionListener(e -> openEcoApp());
        panel.add(openEcoAppButton, gbc);

        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        selectEcoDataButton = new JButton("データベースを選択...");
        selectEcoDataButton.setToolTipText("エコ管理が使う hotel_cleaning.db です。通常は自動で選択されます");
        selectEcoDataButton.addActionListener(e -> selectEcoDatabase());
        panel.add(selectEcoDataButton, gbc);

        gbc.gridx = 0; gbc.gridy = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("部屋データファイル:"), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        selectRoomFileButton = new JButton(ROOM_FILE_BUTTON_DEFAULT_TEXT);
        selectRoomFileButton.setToolTipText("通常はエコ管理で読み込んだCSVが自動で入ります。別のCSVを使う場合だけ、ここから選択してください");
        selectRoomFileButton.addActionListener(this::selectRoomFile);
        panel.add(selectRoomFileButton, gbc);

        gbc.gridx = 0; gbc.gridy = 2; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("シフトファイル:"), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        selectShiftFileButton = new JButton("Excelファイルを選択...");
        selectShiftFileButton.addActionListener(this::selectShiftFile);
        panel.add(selectShiftFileButton, gbc);

        gbc.gridwidth = 1;
        gbc.gridx = 0; gbc.gridy = 3; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("対象日:"), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        selectDateButton = new JButton("日付を選択...");
        selectDateButton.addActionListener(this::selectDate);
        panel.add(selectDateButton, gbc);

        return panel;
    }

    private JPanel createButtonPanel() {
        // ★ボタン分割: ボタンが6個になったため、設定系（上段）と実行系（下段）の2行構成にする
        JPanel panel = new JPanel(new GridLayout(2, 1));
        JPanel settingsRow = new JPanel(new FlowLayout());
        JPanel executionRow = new JPanel(new FlowLayout());

        brokenRoomSettingsButton = new JButton("故障部屋・ウォークイン");
        brokenRoomSettingsButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        brokenRoomSettingsButton.setPreferredSize(new Dimension(190, 35));
        brokenRoomSettingsButton.setBackground(new Color(255, 140, 0));
        brokenRoomSettingsButton.setForeground(Color.BLACK);
        brokenRoomSettingsButton.addActionListener(e -> openBrokenRoomSettings());
        brokenRoomSettingsButton.setEnabled(false);
        settingsRow.add(brokenRoomSettingsButton);

        pendingRoomSettingsButton = new JButton("未チェックイン設定");
        pendingRoomSettingsButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        pendingRoomSettingsButton.setPreferredSize(new Dimension(150, 35));
        pendingRoomSettingsButton.setBackground(new Color(255, 140, 0));
        pendingRoomSettingsButton.setForeground(Color.BLACK);
        pendingRoomSettingsButton.addActionListener(this::openPendingRoomSettings);
        // 常に押下可能とし、ファイル未選択時はクリック時にエラーダイアログで案内する
        settingsRow.add(pendingRoomSettingsButton);

        // ★残し部屋(事前設定): 残し部屋設定ボタン（調整画面の残し部屋設定ボタンと同系色）
        excludedRoomSettingsButton = new JButton("残し部屋設定");
        excludedRoomSettingsButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        excludedRoomSettingsButton.setPreferredSize(new Dimension(150, 35));
        excludedRoomSettingsButton.setBackground(new Color(255, 200, 100));
        excludedRoomSettingsButton.setForeground(Color.BLACK);
        excludedRoomSettingsButton.addActionListener(this::openExcludedRoomSettings);
        excludedRoomSettingsButton.setEnabled(false);
        settingsRow.add(excludedRoomSettingsButton);

        // ★レイトアウト: レイトアウト設定ボタン
        lateOutSettingsButton = new JButton("レイトアウト設定");
        lateOutSettingsButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        lateOutSettingsButton.setPreferredSize(new Dimension(150, 35));
        lateOutSettingsButton.setBackground(new Color(147, 112, 219));
        lateOutSettingsButton.setForeground(Color.BLACK);
        lateOutSettingsButton.addActionListener(this::openLateOutSettings);
        lateOutSettingsButton.setEnabled(false);
        settingsRow.add(lateOutSettingsButton);

        // ★備考共有: 備考設定ボタン（調整画面の備考設定ボタンと同系色）
        remarksSettingsButton = new JButton("備考設定");
        remarksSettingsButton.setFont(new Font("MS Gothic", Font.BOLD, 12));
        remarksSettingsButton.setPreferredSize(new Dimension(150, 35));
        remarksSettingsButton.setBackground(new Color(200, 230, 180));
        remarksSettingsButton.setForeground(Color.BLACK);
        remarksSettingsButton.setToolTipText("部屋ごとの備考を入力します。調整画面の「備考設定」と内容を共有します");
        remarksSettingsButton.addActionListener(this::openRemarksSettings);
        remarksSettingsButton.setEnabled(false);
        settingsRow.add(remarksSettingsButton);

        processButton = new JButton("処理実行");
        processButton.setFont(new Font("MS Gothic", Font.BOLD, 14));
        processButton.setPreferredSize(new Dimension(120, 35));
        processButton.addActionListener(this::processData);

        viewResultsButton = new JButton("結果表示");
        viewResultsButton.setFont(new Font("MS Gothic", Font.BOLD, 14));
        viewResultsButton.setPreferredSize(new Dimension(120, 35));
        viewResultsButton.addActionListener(this::viewResults);
        viewResultsButton.setEnabled(false);

        executionRow.add(processButton);
        executionRow.add(viewResultsButton);

        panel.add(settingsRow);
        panel.add(executionRow);

        return panel;
    }

    private void openBrokenRoomSettings() {
        if (selectedRoomFile == null) {
            JOptionPane.showMessageDialog(this,
                    "部屋データファイルを先に選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        try {
            // 前回の選択を引き継ぎ、再オープン時に設定済みの部屋をチェック済みで表示する
            BrokenRoomSelectionDialog dialog = new BrokenRoomSelectionDialog(
                    this, selectedRoomFile, selectedBrokenRoomsForCleaning);
            dialog.setVisible(true);

            if (dialog.getDialogResult()) {
                selectedBrokenRoomsForCleaning = dialog.getSelectedRoomsForCleaning();

                appendLog("故障部屋・ウォークイン設定が完了しました:");
                appendLog("  清掃対象に追加する故障部屋・ウォークイン: " + selectedBrokenRoomsForCleaning.size() + "室");

                if (!selectedBrokenRoomsForCleaning.isEmpty()) {
                    for (String roomNumber : new TreeSet<>(selectedBrokenRoomsForCleaning)) {
                        appendLog("    " + roomNumber);
                    }
                    brokenRoomSettingsButton.setBackground(new Color(34, 139, 34));
                    brokenRoomSettingsButton.setForeground(Color.BLACK);
                } else {
                    // 全て解除して設定完了した場合は未設定の表示に戻す
                    brokenRoomSettingsButton.setBackground(new Color(255, 140, 0));
                    brokenRoomSettingsButton.setForeground(Color.BLACK);
                    brokenRoomSettingsButton.setText("故障部屋・ウォークイン");
                }
            }

        } catch (Exception ex) {
            LOGGER.severe("故障部屋・ウォークイン設定ダイアログでエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "故障部屋・ウォークイン設定でエラーが発生しました: " + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * ★残し部屋(事前設定): 残し部屋設定ダイアログを開く
     */
    private void openExcludedRoomSettings(ActionEvent e) {
        if (selectedRoomFile == null) {
            JOptionPane.showMessageDialog(this,
                    "部屋データファイルを先に選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        try {
            PreExcludedRoomSelectionDialog dialog = new PreExcludedRoomSelectionDialog(this, selectedRoomFile);
            dialog.setVisible(true);

            if (dialog.getDialogResult()) {
                preExcludedRooms = dialog.getSelectedExcludedRooms();

                appendLog("残し部屋設定が完了しました:");
                appendLog("  清掃対象から除外する残し部屋: " + preExcludedRooms.size() + "室");

                if (!preExcludedRooms.isEmpty()) {
                    for (String roomNumber : preExcludedRooms) {
                        appendLog("    " + roomNumber);
                    }
                    excludedRoomSettingsButton.setBackground(new Color(34, 139, 34));
                    excludedRoomSettingsButton.setForeground(Color.BLACK);
                } else {
                    excludedRoomSettingsButton.setBackground(new Color(255, 200, 100));
                    excludedRoomSettingsButton.setForeground(Color.BLACK);
                    excludedRoomSettingsButton.setText("残し部屋設定");
                }
            }

        } catch (Exception ex) {
            LOGGER.severe("残し部屋設定ダイアログでエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "残し部屋設定でエラーが発生しました: " + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void selectRoomFile(ActionEvent e) {
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setFileFilter(new javax.swing.filechooser.FileFilter() {
            @Override
            public boolean accept(File f) {
                return f.isDirectory() || f.getName().toLowerCase().endsWith(".csv");
            }

            @Override
            public String getDescription() {
                return "CSVファイル (*.csv)";
            }
        });

        // ★フォルダー自動検出: 記憶されたデータフォルダーを開いた状態で始める
        applyRememberedDataFolder(fileChooser);

        if (fileChooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File file = fileChooser.getSelectedFile();
            applyRoomFile(file, file.getName(), false);
            appendLog("部屋データファイルを選択しました: " + file.getName());

            // ★フォルダー自動検出: 選択したファイルの親フォルダーを記憶
            rememberDataFolder(file);
        }
    }

    /**
     * 部屋データファイルを設定し、ファイルに紐づく各設定をリセットする。
     *
     * @param fromEcoDatabase エコDBの共有CSVから作った一時ファイルなら true
     */
    private void applyRoomFile(File file, String buttonLabel, boolean fromEcoDatabase) {
        selectedRoomFile = file;
        roomFileFromEcoDatabase = fromEcoDatabase;
        selectRoomFileButton.setText(buttonLabel);

        brokenRoomSettingsButton.setEnabled(true);
        brokenRoomSettingsButton.setText("故障部屋・ウォークイン");
        brokenRoomSettingsButton.setBackground(new Color(255, 140, 0));
        selectedBrokenRoomsForCleaning.clear();

        // ★残し部屋(事前設定): ファイル変更時は残し部屋設定もリセット
        excludedRoomSettingsButton.setText("残し部屋設定");
        excludedRoomSettingsButton.setBackground(new Color(255, 200, 100));
        excludedRoomSettingsButton.setForeground(Color.BLACK);
        preExcludedRooms.clear();
        System.clearProperty("preExcludedRooms");

        // ★レイトアウト: ファイル変更時はレイトアウト設定もリセット
        lateOutSettingsButton.setEnabled(true);
        lateOutSettingsButton.setText("レイトアウト設定");
        lateOutSettingsButton.setBackground(new Color(147, 112, 219));
        System.clearProperty("lateOutRooms");

        // ★備考共有: ファイル変更時は備考もリセット
        RoomRemarksStore.clear();
        updateRemarksButton();

        // ★未チェックイン: ファイル変更時は未チェックイン設定もリセット
        pendingRoomSettingsButton.setText("未チェックイン設定");
        pendingRoomSettingsButton.setBackground(new Color(255, 140, 0));
        pendingRoomSettingsButton.setForeground(Color.BLACK);
        System.clearProperty("pendingRoomSettings");
        PendingRoomChangeStore.clear();

        updateButtonStates();
    }

    private void selectShiftFile(ActionEvent e) {
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setFileFilter(new javax.swing.filechooser.FileFilter() {
            @Override
            public boolean accept(File f) {
                return f.isDirectory() || f.getName().toLowerCase().endsWith(".xlsx");
            }

            @Override
            public String getDescription() {
                return "Excelファイル (*.xlsx)";
            }
        });

        // ★フォルダー自動検出: 記憶されたデータフォルダーを開いた状態で始める
        applyRememberedDataFolder(fileChooser);

        if (fileChooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            selectedShiftFile = fileChooser.getSelectedFile();
            selectShiftFileButton.setText(selectedShiftFile.getName());
            appendLog("シフトファイルを選択しました: " + selectedShiftFile.getName());

            // ★フォルダー自動検出: 選択したファイルの親フォルダーを記憶
            rememberDataFolder(selectedShiftFile);

            updateButtonStates();
        }
    }

    /**
     * ★データベース対応: エコ清掃データベースファイルを選択
     */
    private void selectEcoDatabase() {
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setDialogTitle("エコ清掃データベースを選択");

        // SQLiteデータベースファイルのフィルタを設定
        fileChooser.setFileFilter(new javax.swing.filechooser.FileFilter() {
            @Override
            public boolean accept(File f) {
                return f.isDirectory() || f.getName().toLowerCase().endsWith(".db");
            }

            @Override
            public String getDescription() {
                return "SQLiteデータベース (*.db)";
            }
        });

        // ★フォルダー自動検出: 記憶されたデータフォルダーを開いた状態で始める
        applyRememberedDataFolder(fileChooser);

        File defaultDb = selectedEcoDataFile != null ? selectedEcoDataFile : findDefaultEcoDatabase();
        if (defaultDb != null) {
            fileChooser.setSelectedFile(defaultDb);
        }

        int result = fileChooser.showOpenDialog(this);
        if (result == JFileChooser.APPROVE_OPTION) {
            selectedEcoDataFile = fileChooser.getSelectedFile();
            selectEcoDataButton.setText(selectedEcoDataFile.getName());
            appendLog("エコ清掃データベースを選択しました: " + selectedEcoDataFile.getName());

            // ★フォルダー自動検出: 選択したファイルの親フォルダーを記憶
            rememberDataFolder(selectedEcoDataFile);

            loadRoomFileFromEcoDatabase(false, false);
            updateButtonStates();
        }
    }

    /**
     * ★エコ管理起動: 記憶したエコ管理アプリを起動する（未記憶・見つからない場合は場所を選んでもらう）。
     * アプリは自分のフォルダーの hotel_cleaning.db を使うため、そのフォルダーを作業フォルダーにして起動し、
     * 終了後にそのDBをエコデータとして選択し直して共有CSVを取り込む。
     */
    private void openEcoApp() {
        File appFile = AppSettings.getInstance().getExistingFile(AppSettings.KEY_ECO_APP);
        if (appFile == null) {
            JOptionPane.showMessageDialog(this,
                    "エコ管理アプリ（EcoRoomClean.exe）の場所を選択してください。\n"
                            + "※選択したファイルの場所は記憶され、次回からは自動で使用されます。",
                    "エコ管理アプリの選択", JOptionPane.INFORMATION_MESSAGE);

            JFileChooser fileChooser = new JFileChooser();
            fileChooser.setDialogTitle("エコ管理アプリ（EcoRoomClean）を選択");
            fileChooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                    "エコ管理アプリ (*.exe, *.py)", "exe", "py"));
            if (fileChooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
                return;
            }
            appFile = fileChooser.getSelectedFile();
            AppSettings.getInstance().setPath(AppSettings.KEY_ECO_APP, appFile.getAbsolutePath());
        }

        List<String> command = new ArrayList<>();
        if (appFile.getName().toLowerCase().endsWith(".py")) {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            command.add(isWindows ? "python" : "python3");
        }
        command.add(appFile.getAbsolutePath());

        // 起動前の部屋状態CSVの状態を控えておき、終了後に「今回読み込まれたか」を判定する
        File ecoDbFile = new File(appFile.getParentFile(), "hotel_cleaning.db");
        String roomStatusStampBefore = readRoomStatusStamp(ecoDbFile);

        Process process;
        try {
            process = new ProcessBuilder(command).directory(appFile.getParentFile()).start();
        } catch (Exception ex) {
            LOGGER.warning("エコ管理アプリの起動に失敗しました: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "エコ管理アプリを起動できませんでした:\n" + appFile.getAbsolutePath() + "\n\n" + ex.getMessage()
                            + "\n\n次回起動時に場所を選び直せるよう、記憶した場所をリセットします。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            AppSettings.getInstance().setPath(AppSettings.KEY_ECO_APP, null);
            return;
        }

        appendLog("エコ管理を起動しました: " + appFile.getAbsolutePath());
        appendLog("  エコ管理を閉じると、CSVの内容を自動で読み込みます。");
        openEcoAppButton.setEnabled(false);
        openEcoAppButton.setText("エコ管理を実行中...");

        process.onExit().thenRun(() -> SwingUtilities.invokeLater(() -> {
            openEcoAppButton.setEnabled(true);
            openEcoAppButton.setText("エコ管理を開く");
            appendLog("エコ管理が終了しました。");
            if (!ecoDbFile.exists()) {
                appendLog("エコ清掃データベースが見つかりません: " + ecoDbFile.getAbsolutePath());
                return;
            }
            selectedEcoDataFile = ecoDbFile;
            selectEcoDataButton.setText(ecoDbFile.getName());
            appendLog("エコ清掃データベースを選択しました: " + ecoDbFile.getAbsolutePath());
            // 今回のエコ管理でCSVが読み込まれていれば、それを正とする（手動で選んだCSVがあっても置き換える）。
            // 読み込まれていなければ前回のCSVのままなので、古い日付のものは引き継がない
            boolean importedThisTime = !Objects.equals(roomStatusStampBefore, readRoomStatusStamp(ecoDbFile));
            loadRoomFileFromEcoDatabase(true, importedThisTime);
            updateButtonStates();
        }));
    }

    /**
     * デフォルトの hotel_cleaning.db を探す
     * （エコ管理アプリのフォルダー → 記憶フォルダー → 従来通り作業フォルダーの順）。
     */
    private File findDefaultEcoDatabase() {
        File ecoApp = AppSettings.getInstance().getExistingFile(AppSettings.KEY_ECO_APP);
        if (ecoApp != null) {
            File cand = new File(ecoApp.getParentFile(), "hotel_cleaning.db");
            if (cand.exists()) {
                return cand;
            }
        }
        File dataFolder = AppSettings.getInstance().getExistingFolder(AppSettings.KEY_DATA_FOLDER);
        if (dataFolder != null) {
            File cand = new File(dataFolder, "hotel_cleaning.db");
            if (cand.exists()) {
                return cand;
            }
        }
        File cand = new File(System.getProperty("user.dir"), "hotel_cleaning.db");
        return cand.exists() ? cand : null;
    }

    /**
     * ★CSV共有: エコDBに保存されている部屋状態CSVの識別文字列（ファイル名・日付・読込日時）を返す。
     * エコ管理の起動前後で比べ、今回CSVが読み込まれたかを判定するために使う。保存されていなければ null。
     */
    private String readRoomStatusStamp(File dbFile) {
        if (dbFile == null || !dbFile.exists()) {
            return null;
        }
        try {
            SharedCsvStore.SharedCsv roomStatus = SharedCsvStore.load(dbFile).get(SharedCsvStore.KIND_ROOM_STATUS);
            if (roomStatus == null) {
                return null;
            }
            return roomStatus.fileName + "|" + roomStatus.csvDate + "|" + roomStatus.importedAt
                    + "|" + roomStatus.content.hashCode();
        } catch (Exception ex) {
            LOGGER.warning("共有CSVの確認に失敗しました: " + ex.getMessage());
            return null;
        }
    }

    /**
     * ★CSV共有: エコDBに保存された部屋状態CSV（EcoRoomClean.pyで読み込んだもの）を部屋データとして使う。
     * 対象日（清掃日）はCSVの日付の翌日に合わせる。
     *
     * 前回のCSVを引き継がないよう、今回読み込まれたものでなければ、清掃日が今日以降のCSVだけを使う。
     *
     * @param replaceManualFile true なら手動で選択したCSVがあっても置き換える（エコ管理を閉じた直後）。
     *                          false なら手動で選択したCSVを残す（起動時・データベース選択時）。
     * @param importedThisTime  true なら今回のエコ管理で読み込まれたCSVなので、日付が古くても使う。
     */
    private void loadRoomFileFromEcoDatabase(boolean replaceManualFile, boolean importedThisTime) {
        if (selectedEcoDataFile == null) {
            return;
        }
        boolean manualFileSelected = selectedRoomFile != null && !roomFileFromEcoDatabase;
        if (manualFileSelected && !replaceManualFile) {
            appendLog("手動で選択した部屋データファイルを引き続き使用します（エコDBの部屋状態CSVは使用しません）。");
            return;
        }

        Map<String, SharedCsvStore.SharedCsv> sharedCsvs;
        try {
            sharedCsvs = SharedCsvStore.load(selectedEcoDataFile);
        } catch (Exception ex) {
            LOGGER.warning("共有CSVの読み込みに失敗しました: " + ex.getMessage());
            appendLog("エコDBから部屋状態CSVを読み込めませんでした: " + ex.getMessage());
            return;
        }

        SharedCsvStore.SharedCsv roomStatus = sharedCsvs.get(SharedCsvStore.KIND_ROOM_STATUS);
        if (roomStatus == null) {
            appendLog("エコDBに部屋状態CSVが保存されていません（エコ側でCSV読込を行うと自動で使われます）。");
            return;
        }

        // 前回のCSVは引き継がない: 清掃日（CSVの日付の翌日）が過ぎたもの・日付不明のものは使わない
        if (!importedThisTime
                && (roomStatus.csvDate == null || roomStatus.csvDate.plusDays(1).isBefore(LocalDate.now()))) {
            String dateText = roomStatus.csvDate == null ? "日付不明"
                    : roomStatus.csvDate.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"));
            appendLog("エコDBの部屋状態CSVは前回のものなので使用しません: " + roomStatus.fileName
                    + "（CSVの日付: " + dateText + "）");
            appendLog("  「エコ管理を開く」で今回のCSVを読み込むか、部屋データファイルを手動で選択してください。");
            return;
        }

        File tempFile;
        try {
            tempFile = SharedCsvStore.writeTempFile(roomStatus);
        } catch (Exception ex) {
            LOGGER.warning("共有CSVの一時ファイル作成に失敗しました: " + ex.getMessage());
            appendLog("エコDBの部屋状態CSVを使用できませんでした: " + ex.getMessage());
            return;
        }

        applyRoomFile(tempFile, "エコ管理から: " + roomStatus.fileName, true);
        if (manualFileSelected) {
            appendLog("手動で選択した部屋データファイルを、エコ管理で読み込んだCSVに置き換えました。");
        }
        appendLog("エコDBの部屋状態CSVを使用します: " + roomStatus.fileName
                + "（エコ側の読込日時: " + roomStatus.importedAt + "）");
        if (sharedCsvs.containsKey(SharedCsvStore.KIND_YOYAKU)) {
            appendLog("  予約CSVも共有されています: " + sharedCsvs.get(SharedCsvStore.KIND_YOYAKU).fileName);
        }
        if (sharedCsvs.containsKey(SharedCsvStore.KIND_YOYAKU_CO)) {
            appendLog("  予約詳細CSVも共有されています: " + sharedCsvs.get(SharedCsvStore.KIND_YOYAKU_CO).fileName);
        }

        // 清掃日は部屋状態CSVの日付（1行目1列目）の翌日。対象日をそれに合わせる
        if (roomStatus.csvDate != null) {
            DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
            LocalDate cleaningDate = roomStatus.csvDate.plusDays(1);
            LocalDate previousDate = selectedDate;
            if (!cleaningDate.equals(previousDate)) {
                applySelectedDate(cleaningDate);
            }
            appendLog("  対象日（清掃日）: " + cleaningDate.format(dateFormat)
                    + "（CSVの日付 " + roomStatus.csvDate.format(dateFormat) + " の翌日）");
            if (previousDate != null && !cleaningDate.equals(previousDate)) {
                appendLog("  ※対象日を " + previousDate.format(dateFormat) + " から変更しました。");
            }
        }
    }

    /**
     * ★フォルダー自動検出: 記憶されたデータフォルダーがあれば、
     * ファイル選択ダイアログの初期表示フォルダーとして設定する。
     * （部屋状態CSV・シフトxlsx・エコDBは同一フォルダーに置く運用のため共通で使用）
     */
    private void applyRememberedDataFolder(JFileChooser fileChooser) {
        File dataFolder = AppSettings.getInstance().getExistingFolder(AppSettings.KEY_DATA_FOLDER);
        if (dataFolder != null) {
            fileChooser.setCurrentDirectory(dataFolder);
        }
    }

    /**
     * ★フォルダー自動検出: 選択されたファイルの親フォルダーをデータフォルダーとして記憶する。
     * 次回以降、3つのファイル選択ダイアログはすべてこのフォルダーを開いた状態で始まる。
     */
    private void rememberDataFolder(File selectedFile) {
        if (selectedFile == null) {
            return;
        }
        File parent = selectedFile.getParentFile();
        if (parent != null && parent.isDirectory()) {
            AppSettings.getInstance().setPath(AppSettings.KEY_DATA_FOLDER, parent.getAbsolutePath());
        }
    }

    private void openPendingRoomSettings(ActionEvent e) {
        if (selectedRoomFile == null) {
            JOptionPane.showMessageDialog(this,
                    "部屋データファイルを先に選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        try {
            PendingRoomSelectionDialog dialog = new PendingRoomSelectionDialog(this, selectedRoomFile);
            dialog.setVisible(true);

            if (dialog.getDialogResult()) {
                Map<String, PendingRoomSelectionDialog.PendingRoomInfo> pendingData = dialog.getPendingRoomData();

                long changedCount = pendingData.values().stream()
                        .filter(info -> !"1".equals(info.newStatus) || info.isEco || info.changedTo != null)
                        .count();

                appendLog("未チェックイン部屋設定が完了しました:");
                appendLog("  設定変更された部屋: " + changedCount + "室 / " + pendingData.size() + "室");

                if (changedCount > 0) {
                    pendingData.values().stream()
                            .filter(info -> !"1".equals(info.newStatus) || info.isEco || info.changedTo != null)
                            .forEach(info -> appendLog("    " + info.roomNumber
                                    + (info.changedTo != null ? " → 部屋番号変更: " + info.changedTo : "")
                                    + " → " + info.getStatusDisplay()
                                    + (info.isEco ? ", エコ清掃" : "")));
                }

                if (changedCount > 0) {
                    pendingRoomSettingsButton.setBackground(new Color(34, 139, 34));
                    pendingRoomSettingsButton.setForeground(Color.BLACK);
                } else {
                    pendingRoomSettingsButton.setBackground(new Color(255, 140, 0));
                    pendingRoomSettingsButton.setForeground(Color.BLACK);
                    pendingRoomSettingsButton.setText("未チェックイン設定");
                }
            }

        } catch (Exception ex) {
            LOGGER.severe("未チェックイン設定ダイアログでエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "未チェックイン設定でエラーが発生しました: " + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * ★レイトアウト: レイトアウト設定ダイアログを開く
     */
    private void openLateOutSettings(ActionEvent e) {
        if (selectedRoomFile == null) {
            JOptionPane.showMessageDialog(this,
                    "部屋データファイルを先に選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        try {
            LateOutRoomSelectionDialog dialog = new LateOutRoomSelectionDialog(this, selectedRoomFile);
            dialog.setVisible(true);

            if (dialog.getDialogResult()) {
                Map<String, String> lateOutSettings = dialog.getLateOutSettings();

                appendLog("レイトアウト部屋設定が完了しました:");
                appendLog("  レイトアウト部屋: " + lateOutSettings.size() + "室");
                lateOutSettings.forEach((room, time) ->
                        appendLog("    " + room + " → " + time + "以降清掃"));

                if (!lateOutSettings.isEmpty()) {
                    lateOutSettingsButton.setBackground(new Color(34, 139, 34));
                    lateOutSettingsButton.setForeground(Color.BLACK);
                } else {
                    lateOutSettingsButton.setBackground(new Color(147, 112, 219));
                    lateOutSettingsButton.setForeground(Color.BLACK);
                    lateOutSettingsButton.setText("レイトアウト設定");
                }
            }

        } catch (Exception ex) {
            LOGGER.severe("レイトアウト設定ダイアログでエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "レイトアウト設定でエラーが発生しました: " + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * ★備考共有: 備考設定ダイアログを開く。
     * 備考は RoomRemarksStore で調整画面の「備考設定」と共有される。
     */
    private void openRemarksSettings(ActionEvent e) {
        if (selectedRoomFile == null) {
            JOptionPane.showMessageDialog(this,
                    "部屋データファイルを先に選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        try {
            RoomRemarksDialog dialog = new RoomRemarksDialog(this, selectedRoomFile, selectedBrokenRoomsForCleaning);
            dialog.setVisible(true);

            if (dialog.getDialogResult()) {
                Map<String, String> remarks = new java.util.TreeMap<>(RoomRemarksStore.remarks());
                appendLog("備考設定が完了しました:");
                appendLog("  備考のある部屋: " + remarks.size() + "室");
                remarks.forEach((room, remark) -> appendLog("    " + room + " → " + remark));
            }
            updateRemarksButton();

        } catch (Exception ex) {
            LOGGER.severe("備考設定ダイアログでエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(this,
                    "備考設定でエラーが発生しました: " + ex.getMessage(),
                    "エラー", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * ★備考共有: 備考設定ボタンの表示を現在の備考件数に合わせる。
     * 調整画面側で備考を変更した場合にも合うよう、メイン画面が前面に戻った時にも呼ぶ。
     */
    private void updateRemarksButton() {
        if (remarksSettingsButton == null) return;
        int count = RoomRemarksStore.count();
        if (count > 0) {
            remarksSettingsButton.setText("備考設定 (" + count + "件)");
            remarksSettingsButton.setBackground(new Color(34, 139, 34));
        } else {
            remarksSettingsButton.setText("備考設定");
            remarksSettingsButton.setBackground(new Color(200, 230, 180));
        }
        remarksSettingsButton.setForeground(Color.BLACK);
    }

    private void selectDate(ActionEvent e) {
        Date currentDate = selectedDate != null ?
                java.sql.Date.valueOf(selectedDate) : new Date();

        SpinnerDateModel model = new SpinnerDateModel(currentDate, null, null, Calendar.DAY_OF_MONTH);
        JSpinner spinner = new JSpinner(model);
        JSpinner.DateEditor editor = new JSpinner.DateEditor(spinner, "yyyy年MM月dd日");
        spinner.setEditor(editor);
        spinner.setFont(new Font("MS Gothic", Font.PLAIN, 14));

        JButton todayButton = new JButton("今日の日付");
        todayButton.addActionListener(evt -> spinner.setValue(new Date()));

        JPanel messagePanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();

        gbc.gridx = 0; gbc.gridy = 0;
        gbc.insets = new Insets(5, 5, 10, 5);
        gbc.anchor = GridBagConstraints.WEST;
        messagePanel.add(new JLabel("対象日を選択してください:"), gbc);

        gbc.gridx = 0; gbc.gridy = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        messagePanel.add(spinner, gbc);

        gbc.gridx = 0; gbc.gridy = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        gbc.anchor = GridBagConstraints.CENTER;
        gbc.insets = new Insets(10, 5, 5, 5);
        messagePanel.add(todayButton, gbc);

        int result = JOptionPane.showConfirmDialog(
                this,
                messagePanel,
                "日付選択",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
        );

        if (result == JOptionPane.OK_OPTION) {
            Date selectedDateValue = (Date) spinner.getValue();
            applySelectedDate(selectedDateValue.toInstant()
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDate());
        }
    }

    private void applySelectedDate(LocalDate date) {
        selectedDate = date;
        selectDateButton.setText(selectedDate.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日")));
        appendLog("対象日を設定しました: " + selectedDate.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日")));
        updateButtonStates();
    }

    private void updateButtonStates() {
        boolean canProcess = selectedRoomFile != null && selectedShiftFile != null && selectedDate != null;
        processButton.setEnabled(canProcess);
        brokenRoomSettingsButton.setEnabled(selectedRoomFile != null);
        lateOutSettingsButton.setEnabled(selectedRoomFile != null);
        remarksSettingsButton.setEnabled(selectedRoomFile != null);
        // 未チェックイン設定ボタンは常に押下可能（未選択時はクリック時にエラーダイアログで案内）
        // ★残し部屋(事前設定): 部屋データファイル選択後に有効化
        excludedRoomSettingsButton.setEnabled(selectedRoomFile != null);
    }

    private void processData(ActionEvent e) {
        if (selectedRoomFile == null || selectedShiftFile == null || selectedDate == null) {
            JOptionPane.showMessageDialog(this, "必要なファイルと日付を選択してください。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        processButton.setEnabled(false);
        processButton.setText("処理中...");

        try {
            executeProcessingWithWorker();
        } catch (Exception ex) {
            String errorMsg = "処理中にエラーが発生しました: " + ex.getMessage();
            appendLog("エラー: " + errorMsg);
            LOGGER.severe(errorMsg);
            ex.printStackTrace();
            JOptionPane.showMessageDialog(this, errorMsg, "エラー", JOptionPane.ERROR_MESSAGE);
            processButton.setEnabled(true);
            processButton.setText("処理実行");
        }
    }

    /**
     * 処理実行（ダイアログ操作はEDT、最適化はバックグラウンド）
     */
    private void executeProcessingWithWorker() {
        // === Phase 1: データ読み込み・ダイアログ操作（EDT上で実行） ===
        appendLog("\n=== 処理開始 ===");

        if (selectedEcoDataFile != null) {
            System.setProperty("ecoDataFile", selectedEcoDataFile.getAbsolutePath());
            appendLog("エコ清掃データベースを設定: " + selectedEcoDataFile.getName());
            appendLog("  → " + selectedEcoDataFile.getAbsolutePath());
        }

        if (!selectedBrokenRoomsForCleaning.isEmpty()) {
            // ★注: ウォークイン部屋も同じプロパティで渡す（FileProcessor側の既存バイパス処理を流用するためプロパティ名は維持）
            String brokenRoomsStr = String.join(",", selectedBrokenRoomsForCleaning);
            System.setProperty("selectedBrokenRooms", brokenRoomsStr);
            appendLog("清掃対象の故障部屋・ウォークインを設定: " + selectedBrokenRoomsForCleaning.size() + "室");
        } else {
            System.clearProperty("selectedBrokenRooms");
        }

        // ★残し部屋(事前設定): 残し部屋のシステムプロパティを設定/クリア
        if (!preExcludedRooms.isEmpty()) {
            String preExcludedRoomsStr = String.join(",", preExcludedRooms);
            System.setProperty("preExcludedRooms", preExcludedRoomsStr);
            appendLog("残し部屋(清掃対象から除外)を設定: " + preExcludedRooms.size() + "室");
        } else {
            System.clearProperty("preExcludedRooms");
        }

        // 1. 部屋データの読み込み
        appendLog("部屋データを読み込み中...");
        final FileProcessor.CleaningData cleaningData = FileProcessor.processRoomFile(selectedRoomFile, selectedDate);
        appendLog(String.format("部屋データ読み込み完了: 本館%d室, 別館%d室, エコ%d室, 故障%d室",
                cleaningData.totalMainRooms, cleaningData.totalAnnexRooms,
                cleaningData.ecoRooms.size(), cleaningData.totalBrokenRooms));

        // ★残し部屋(事前設定): 除外結果のログ出力
        if (!cleaningData.preExcludedRooms.isEmpty()) {
            appendLog(String.format("残し部屋(事前設定)により%d室を清掃対象から除外しました:",
                    cleaningData.preExcludedRooms.size()));
            for (FileProcessor.Room room : cleaningData.preExcludedRooms) {
                appendLog("    " + room.roomNumber + " (" + room.roomType + ", " + room.building + ")");
            }
        }

        // エコ清掃警告チェック
        if (!cleaningData.ecoWarnings.isEmpty()) {
            appendLog("\n【エコ清掃警告】");
            appendLog("エコ清掃情報に以下の問題が検出されました:");
            for (String warning : cleaningData.ecoWarnings) {
                appendLog("  " + warning);
            }
            appendLog("");

            StringBuilder warningMessage = new StringBuilder();
            warningMessage.append("エコ清掃情報に ").append(cleaningData.ecoWarnings.size())
                    .append(" 件の警告があります:\n\n");

            int displayCount = Math.min(10, cleaningData.ecoWarnings.size());
            for (int i = 0; i < displayCount; i++) {
                warningMessage.append("• ").append(cleaningData.ecoWarnings.get(i)).append("\n");
            }

            if (cleaningData.ecoWarnings.size() > 10) {
                warningMessage.append("\n... 他 ").append(cleaningData.ecoWarnings.size() - 10)
                        .append(" 件の警告があります。\n詳細はログをご確認ください。");
            }

            int result = JOptionPane.showConfirmDialog(
                    this,
                    warningMessage.toString(),
                    "エコ清掃情報の警告",
                    JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );

            if (result != JOptionPane.OK_OPTION) {
                appendLog("処理がユーザーによってキャンセルされました。");
                processButton.setEnabled(true);
                processButton.setText("処理実行");
                return;
            }
        }

        // 2. スタッフデータの読み込み
        appendLog("スタッフデータを読み込み中...");
        final List<FileProcessor.Staff> availableStaff = FileProcessor.getAvailableStaff(selectedShiftFile, selectedDate);
        appendLog(String.format("利用可能スタッフ: %d人", availableStaff.size()));

        if (availableStaff.isEmpty()) {
            appendLog("警告: 利用可能なスタッフが見つかりませんでした。");
            JOptionPane.showMessageDialog(this, "指定日に利用可能なスタッフが見つかりませんでした。",
                    "警告", JOptionPane.WARNING_MESSAGE);
            processButton.setEnabled(true);
            processButton.setText("処理実行");
            return;
        }

        // 3. フロア情報の構築
        appendLog("フロア情報を構築中...");
        final List<AdaptiveRoomOptimizer.FloorInfo> floors = buildFloorInfo(cleaningData);
        appendLog(String.format("フロア情報構築完了: %d階層", floors.size()));

        // 4. 大浴場清掃タイプの選択
        final AdaptiveRoomOptimizer.BathCleaningType bathType = selectBathCleaningType();

        // ★★変更: 5と5.5をループ化（割り振り画面の「スタッフ選択に戻る」でやり直し可能）
        List<StaffPointConstraint> tmpConstraints;
        Map<String, NormalRoomDistributionDialog.StaffDistribution> tmpDistribution;
        List<StaffPointConstraint> previousConstraints = null;  // ★★追加: 「戻る」時の設定復元用
        while (true) {
            // 5. ポイント制限の設定(大浴場清掃スタッフ選択機能付き)
            tmpConstraints = selectStaffPointConstraintsWithBathCleaning(availableStaff, bathType, previousConstraints);

            // 5.5. ★新機能: 通常清掃部屋の事前割り振り設定
            appendLog("通常清掃部屋の割り振りパターンを設定中...");
            tmpDistribution = selectNormalRoomDistribution(
                    cleaningData.totalMainRooms, cleaningData.totalAnnexRooms,
                    tmpConstraints, availableStaff, bathType, floors);

            if (!distributionBackRequested) {
                break;  // OKまたはキャンセル → 従来どおり次へ進む
            }
            previousConstraints = tmpConstraints;  // ★★追加: 今回の設定を次回表示用に保持
            appendLog("「スタッフ選択に戻る」が選択されました。ポイント制限設定からやり直します。");
        }
        final List<StaffPointConstraint> pointConstraints = tmpConstraints;
        final Map<String, NormalRoomDistributionDialog.StaffDistribution> roomDistribution = tmpDistribution;
        // ★除外タイプ: スタッフごとの除外タイプを部屋番号確定（RoomNumberAssigner）へ反映する
        //   （未設定・キャンセル時は空になり従来動作に戻る）
        AdaptiveRoomOptimizer.setStaffExcludedRoomTypes(roomDistribution, cleaningData.roomsToClean);
        // ★指定部屋: スタッフごとの「必ず清掃する部屋」を最適化（CP-SAT）と部屋番号確定へ反映する
        AdaptiveRoomOptimizer.setStaffSpecifiedRooms(roomDistribution, cleaningData.roomsToClean);

        // 大浴場清掃スタッフの集計
        final long bathStaffCount = pointConstraints.stream()
                .mapToLong(constraint -> constraint.isBathCleaningStaff ? 1 : 0)
                .sum();

        // ★追加: 備品発注担当スタッフの集計
        final long suppliesStaffCount = pointConstraints.stream()
                .mapToLong(constraint -> constraint.isSuppliesOrderStaff ? 1 : 0)
                .sum();

        if (!pointConstraints.isEmpty()) {
            appendLog(String.format("ポイント制限が設定されました: %d人", pointConstraints.size()));
            appendLog(String.format("大浴場清掃スタッフ: %d人", bathStaffCount));
            appendLog(String.format("備品発注担当スタッフ: %d人", suppliesStaffCount));
            pointConstraints.forEach(constraint -> {
                String bathInfo = constraint.isBathCleaningStaff ? " [大浴場清掃担当]" : "";
                String suppliesInfo = constraint.isSuppliesOrderStaff ? " [備品発注担当]" : "";
                appendLog(String.format("  %s: %s, %s%s%s",
                        constraint.staffName,
                        constraint.getConstraintDisplay(),
                        constraint.buildingAssignment.displayName,
                        bathInfo,
                        suppliesInfo));
            });
        } else {
            appendLog("ポイント制限は設定されませんでした(全員均等配分)");
        }

        // ★追加: 部屋割り振り結果の表示
        if (roomDistribution != null && !roomDistribution.isEmpty()) {
            appendLog("通常清掃部屋割り振り設定:");
            roomDistribution.values().forEach(dist -> {
                String floorInfo = (dist.preferredFloors != null && !dist.preferredFloors.isEmpty())
                        ? " [指定階: " + dist.getPreferredFloorsText() + "]" : "";
                if (dist.specifiedRooms != null && !dist.specifiedRooms.isEmpty()) {
                    floorInfo += " [指定部屋: " + dist.getSpecifiedRoomsText() + "]";
                }
                if (dist.excludedFloors != null && !dist.excludedFloors.isEmpty()) {
                    floorInfo += " [除外階: " + dist.getExcludedFloorsText() + "]";
                }
                if (dist.excludedRoomTypes != null && !dist.excludedRoomTypes.isEmpty()) {
                    floorInfo += " [除外タイプ: " + dist.getExcludedRoomTypesText() + "]";
                }
                String linenInfo = dist.isLinenClosetCleaning
                        ? String.format(" [リネン庫: %d階分]", dist.linenClosetFloorCount) : "";
                appendLog(String.format("  %s: %d部屋 (%s)%s%s",
                        dist.staffName, dist.assignedRooms, dist.buildingAssignment, floorInfo, linenInfo));
            });
        }

        // ★★追加: 階別の手動割り当てが使われた場合は、CP-SATを通さず手動レイアウトで確定
        if (lastManualLayout != null && !lastManualLayout.isEmpty()) {
            appendLog("階別の手動割り当てを使用します（CP-SAT自動配分はスキップ）");

            final int manualTotalRooms = cleaningData.totalMainRooms + cleaningData.totalAnnexRooms;
            final AdaptiveRoomOptimizer.AdaptiveLoadConfig manualConfig =
                    createAdaptiveConfigWithPointConstraints(
                            availableStaff, manualTotalRooms,
                            cleaningData.totalMainRooms, cleaningData.totalAnnexRooms,
                            bathType, pointConstraints, roomDistribution);

            List<AdaptiveRoomOptimizer.StaffAssignment> manualAssignments =
                    ManualFloorAssignmentDialog.buildStaffAssignments(
                            lastManualLayout, cleaningData, availableStaff, roomDistribution, bathType);

            Map<String, List<FileProcessor.Room>> manualDetailed = new HashMap<>();
            try {
                RoomNumberAssigner assigner = new RoomNumberAssigner(cleaningData);
                manualDetailed = assigner.assignDetailedRooms(manualAssignments);
                appendLog("手動割り当ての部屋番号確定が完了しました。");
                // ★★★本館ツイン統合: 1人1部屋に収まらなかった場合の警告を表示（許容・警告のみ）
                for (String warn : assigner.getTwinWarnings()) {
                    appendLog("【本館ツイン警告】" + warn);
                }
                // ★レイトアウト: 大浴場清掃スタッフから移せなかった場合の警告を表示
                for (String warn : assigner.getLateOutWarnings()) {
                    appendLog("【レイトアウト警告】" + warn);
                }
                // ★除外タイプ: 除外を守れず緩めて割り当てた場合の警告を表示
                for (String warn : assigner.getExcludedTypeWarnings()) {
                    appendLog("【除外タイプ警告】" + warn);
                }
                // ★指定部屋: 指定どおりに割り振れなかった場合の警告を表示
                for (String warn : assigner.getSpecifiedRoomWarnings()) {
                    appendLog("【指定部屋警告】" + warn);
                }
                // ★未割り当て表示: 未割り当てに残った部屋を処理ログに表示
                appendUnassignedRoomsLog(assigner.getUnassignedRooms());
            } catch (Exception ex) {
                appendLog("手動割り当ての部屋番号確定に失敗しましたが続行します: " + ex.getMessage());
            }

            AdaptiveRoomOptimizer.OptimizationResult manualResult =
                    new AdaptiveRoomOptimizer.OptimizationResult(manualAssignments, manualConfig, selectedDate);
            lastResult = new ProcessingResult(cleaningData, manualResult, manualDetailed);
            viewResultsButton.setEnabled(true);

            appendLog("\n=== 処理完了（階別の手動割り当て） ===");
            JOptionPane.showMessageDialog(RoomAssignmentApplication.this,
                    "階別の手動割り当てで処理が完了しました。\n結果表示ボタンで「清掃割り当て調整」を確認してください。",
                    "完了", JOptionPane.INFORMATION_MESSAGE);
            return;  // ★ 以降のCP-SAT/SwingWorkerパスへは進まない
        }

        // 6. 適応型設定の作成
        appendLog("最適化設定を作成中...");
        final int totalRooms = cleaningData.totalMainRooms + cleaningData.totalAnnexRooms;
        final AdaptiveRoomOptimizer.AdaptiveLoadConfig config = createAdaptiveConfigWithPointConstraints(
                availableStaff, totalRooms, cleaningData.totalMainRooms, cleaningData.totalAnnexRooms,
                bathType, pointConstraints, roomDistribution);

        // ★★追加: リネン庫設定の事前バリデーション
        // リネン庫フロアのハード制約が原理的に成立しない設定の場合は、最適化を実行せずに中止する
        {
            int mainFloorCount = 0;
            int annexFloorCount = 0;
            for (AdaptiveRoomOptimizer.FloorInfo fi : floors) {
                if (fi.isMainBuilding) mainFloorCount++;
                else annexFloorCount++;
            }
            List<String> linenErrors = RoomAssignmentCPSATOptimizer.validateLinenClosetFeasibility(
                    config, mainFloorCount, annexFloorCount);
            if (!linenErrors.isEmpty()) {
                appendLog("\n【リネン庫設定エラー】以下の問題により処理を中止しました:");
                for (String err : linenErrors) {
                    appendLog("  " + err);
                }
                JOptionPane.showMessageDialog(this,
                        "リネン庫フロアの割り当てが成立しません:\n\n" +
                                String.join("\n", linenErrors) +
                                "\n\n通常清掃部屋割り振り設定を見直してください。",
                        "リネン庫設定エラー", JOptionPane.ERROR_MESSAGE);
                processButton.setEnabled(true);
                processButton.setText("処理実行");
                return;
            }
        }

        // === Phase 2: 最適化実行（バックグラウンドスレッド） ===
        appendLog("最適化を実行中（最大7つの解を探索）...");

        final AdaptiveRoomOptimizer.AdaptiveOptimizer optimizer =
                new AdaptiveRoomOptimizer.AdaptiveOptimizer(floors, config);

        new SwingWorker<AdaptiveRoomOptimizer.MultiOptimizationResult, String>() {
            @Override
            protected AdaptiveRoomOptimizer.MultiOptimizationResult doInBackground() {
                // 進捗リスナーを設定（LOGGERの出力をGUIに転送）
                RoomAssignmentCPSATOptimizer.setProgressListener(msg -> publish(msg));
                return optimizer.optimizeMultiple(selectedDate);
            }

            @Override
            protected void process(List<String> chunks) {
                // バックグラウンドからのログメッセージをGUIに表示
                for (String msg : chunks) {
                    logArea.append(msg + "\n");
                    logArea.setCaretPosition(logArea.getDocument().getLength());
                }
            }

            @Override
            protected void done() {
                // 進捗リスナーを解除
                RoomAssignmentCPSATOptimizer.setProgressListener(null);

                try {
                    AdaptiveRoomOptimizer.MultiOptimizationResult multiResult = get();
                    appendLog(String.format("最適化完了: %d個の解が見つかりました", multiResult.totalSolutionCount));

                    // 8. 部屋番号の割り当て
                    Map<String, List<FileProcessor.Room>> detailedAssignments = new HashMap<>();
                    try {
                        RoomNumberAssigner assigner = new RoomNumberAssigner(cleaningData);
                        detailedAssignments = assigner.assignDetailedRooms(multiResult.getAssignments(0));
                        appendLog("部屋番号の詳細割り当てが完了しました。");
                        // ★★★本館ツイン統合: 1人1部屋に収まらなかった場合の警告を表示（許容・警告のみ）
                        for (String warn : assigner.getTwinWarnings()) {
                            appendLog("【本館ツイン警告】" + warn);
                        }
                        // ★レイトアウト: 大浴場清掃スタッフから移せなかった場合の警告を表示
                        for (String warn : assigner.getLateOutWarnings()) {
                            appendLog("【レイトアウト警告】" + warn);
                        }
                        // ★除外タイプ: 除外を守れず緩めて割り当てた場合の警告を表示
                        for (String warn : assigner.getExcludedTypeWarnings()) {
                            appendLog("【除外タイプ警告】" + warn);
                        }
                        // ★指定部屋: 指定どおりに割り振れなかった場合の警告を表示
                        for (String warn : assigner.getSpecifiedRoomWarnings()) {
                            appendLog("【指定部屋警告】" + warn);
                        }
                        // ★未割り当て表示: 未割り当てに残った部屋を処理ログに表示
                        appendUnassignedRoomsLog(assigner.getUnassignedRooms());
                    } catch (Exception ex) {
                        appendLog("部屋番号の詳細割り当てに失敗しましたが、処理を続行します: " + ex.getMessage());
                    }

                    // 9. 結果を保存
                    lastResult = new ProcessingResult(cleaningData, multiResult, detailedAssignments);
                    viewResultsButton.setEnabled(true);

                    // 10. 結果サマリーの表示
                    appendLog("\n=== 処理完了 ===");
                    multiResult.printDetailedSummary();

                    appendLog("\n結果表示ボタンで詳細を確認できます。");
                    if (multiResult.hasMultipleSolutions()) {
                        appendLog(String.format("★ %d個の解が生成されました。結果画面で切り替えできます。", multiResult.totalSolutionCount));
                    }

                    long selectedBrokenRoomsForCleaningCount = cleaningData.brokenRooms.stream()
                            .filter(r -> cleaningData.mainRooms.contains(r) || cleaningData.annexRooms.contains(r))
                            .count();

                    String solutionInfo = multiResult.hasMultipleSolutions()
                            ? String.format("\n生成された解の数: %d個（結果画面で切り替え可能）", multiResult.totalSolutionCount)
                            : "";

                    JOptionPane.showMessageDialog(RoomAssignmentApplication.this,
                            String.format("処理が完了しました。\n\n利用可能スタッフ: %d人\n清掃対象部屋: %d室\n" +
                                            "制限設定スタッフ: %d人\n大浴場清掃スタッフ: %d人\n故障部屋(清掃対象): %d室%s\n\n結果表示ボタンで詳細を確認してください。",
                                    availableStaff.size(), totalRooms, pointConstraints.size(), bathStaffCount,
                                    selectedBrokenRoomsForCleaningCount, solutionInfo),
                            "処理完了", JOptionPane.INFORMATION_MESSAGE);

                    // ★追加: 未割当ECOの警告（ECO上限設定等により配りきれなかった場合）
                    try {
                        int unassignedEco = RoomAssignmentCPSATOptimizer.countUnassignedEco(
                                multiResult.getAssignments(0), floors);
                        if (unassignedEco > 0) {
                            appendLog(String.format("【警告】ECO %d室が未割当です。", unassignedEco));
                            JOptionPane.showMessageDialog(RoomAssignmentApplication.this,
                                    String.format("ECO %d室がどのスタッフにも割り振られていません。\n" +
                                                    "ECO上限の設定がきつい可能性があります。\n" +
                                                    "必要に応じて「通常清掃割り振り設定」のECO上限を見直してください。",
                                            unassignedEco),
                                    "ECO未割当の警告", JOptionPane.WARNING_MESSAGE);
                        }
                    } catch (Exception ecoEx) {
                        // 警告計算の失敗は処理結果に影響させない
                        LOGGER.warning("未割当ECOチェックに失敗: " + ecoEx.getMessage());
                    }

                    // ★★追加: リネン庫割り当ての通知
                    //   清掃担当外の階（未販売階など）をリネン庫担当した場合や、
                    //   リネン庫フロアが要求階数に対して不足した場合に知らせる
                    try {
                        List<String> linenWarns = AdaptiveRoomOptimizer.buildLinenFloorWarnings(
                                multiResult.getAssignments(0));
                        if (!linenWarns.isEmpty()) {
                            for (String warn : linenWarns) {
                                appendLog("【リネン庫】" + warn);
                            }
                            JOptionPane.showMessageDialog(RoomAssignmentApplication.this,
                                    "リネン庫フロアの割り当てに関するお知らせ:\n\n" +
                                            String.join("\n", linenWarns),
                                    "リネン庫割り当ての通知", JOptionPane.WARNING_MESSAGE);
                        }
                    } catch (Exception linenEx) {
                        // 通知計算の失敗は処理結果に影響させない
                        LOGGER.warning("リネン庫割り当て通知の作成に失敗: " + linenEx.getMessage());
                    }

                } catch (Exception ex) {
                    String errorMsg = "最適化中にエラーが発生しました: " + ex.getMessage();
                    appendLog("エラー: " + errorMsg);
                    LOGGER.severe(errorMsg);
                    ex.printStackTrace();
                    JOptionPane.showMessageDialog(RoomAssignmentApplication.this,
                            errorMsg, "エラー", JOptionPane.ERROR_MESSAGE);
                } finally {
                    processButton.setEnabled(true);
                    processButton.setText("処理実行");
                }
            }
        }.execute();
    }
    /**
     * ★新規追加: roomDistribution を含む AdaptiveLoadConfig を作成
     */
    private AdaptiveRoomOptimizer.AdaptiveLoadConfig createAdaptiveConfigWithPointConstraints(
            List<FileProcessor.Staff> availableStaff,
            int totalRooms,
            int mainBuildingRooms,
            int annexBuildingRooms,
            AdaptiveRoomOptimizer.BathCleaningType bathType,
            List<StaffPointConstraint> pointConstraints,
            Map<String, NormalRoomDistributionDialog.StaffDistribution> roomDistribution) {  // ★パラメータ追加

        return AdaptiveRoomOptimizer.AdaptiveLoadConfig.createAdaptiveConfigWithBathSelection(
                availableStaff,
                totalRooms,
                mainBuildingRooms,
                annexBuildingRooms,
                bathType,
                pointConstraints,
                roomDistribution);
    }

    /**
     * ★新機能: 通常清掃部屋の事前割り振り設定ダイアログ
     * ★★修正: FileProcessorから直接部屋データを読み込み、6区分を集計（ECO対応）
     */
    private Map<String, NormalRoomDistributionDialog.StaffDistribution> selectNormalRoomDistribution(
            int mainRooms, int annexRooms,
            List<StaffPointConstraint> pointConstraints,
            List<FileProcessor.Staff> availableStaff,
            AdaptiveRoomOptimizer.BathCleaningType bathType,
            List<AdaptiveRoomOptimizer.FloorInfo> floors) {

        // ★★追加: 手動レイアウトをリセット（今回未使用なら null のまま＝従来フロー）
        this.lastManualLayout = null;
        this.distributionBackRequested = false;  // ★★追加: 戻るフラグをリセット

        // ★★必須清掃: 静的設定をリセットする。
        //   OKで確定した場合のみ applyRequiredCleaningSettings で再設定されるため、
        //   ダイアログをキャンセルした場合に前回実行時の必須設定が残ることを防ぐ。
        //   （前回選択の記憶 lastRequiredCleaningFloors/Rooms は保持し、次回表示時に復元する）
        AdaptiveRoomOptimizer.setRequiredCleaningRooms(null);
        RoomAssignmentCPSATOptimizer.setRequiredCleaningCounts(null, null, null);

        // ★修正: ECO部屋はCP-SATが自動配分するため、通常室（シングル等・ツイン）のみ集計
        int totalMainSingleRooms = 0;
        int totalMainTwinRooms = 0;
        int totalAnnexSingleRooms = 0;
        int totalAnnexTwinRooms = 0;

        // ★★追加: リネン庫対象階の選択肢用に、建物の全フロア（未販売階・故障・事前除外含む）を収集
        Set<Integer> allMainFloorsForLinen = new HashSet<>();
        Set<Integer> allAnnexFloorsForLinen = new HashSet<>();

        // ★★必須清掃: 「必須清掃設定」の選択肢となる通常清掃部屋（非ECO）を収集
        List<FileProcessor.Room> requiredSelectableRooms = new ArrayList<>();

        try {
            FileProcessor.CleaningData cleaningData = FileProcessor.processRoomFile(selectedRoomFile, selectedDate);

            for (FileProcessor.Room room : cleaningData.mainRooms) {
                if (room.isEcoClean) continue; // ECOはスキップ（CP-SATが担当）
                if ("T".equals(room.roomType)) {
                    totalMainTwinRooms++;
                } else {
                    totalMainSingleRooms++;
                }
                requiredSelectableRooms.add(room);  // ★★必須清掃: 非ECOの本館通常清掃部屋
            }

            for (FileProcessor.Room room : cleaningData.annexRooms) {
                if (room.isEcoClean) continue; // ECOはスキップ（CP-SATが担当）
                if ("T".equals(room.roomType)) {
                    totalAnnexTwinRooms++;
                } else {
                    totalAnnexSingleRooms++;
                }
                requiredSelectableRooms.add(room);  // ★★必須清掃: 非ECOの別館通常清掃部屋
            }

            appendLog(String.format("部屋タイプ集計: 本館(S:%d, T:%d), 別館(S:%d, T:%d) ※ECOはCP-SAT自動配分",
                    totalMainSingleRooms, totalMainTwinRooms,
                    totalAnnexSingleRooms, totalAnnexTwinRooms));

            // ★★追加: 階別在庫を構築（手動割り当ての階プルダウン・検証用）
            this.pendingManualInventory = ManualFloorAssignmentDialog.buildInventory(cleaningData);

            // ★★追加: 建物の全フロアを収集（清掃対象・故障・未販売・事前除外の全部屋から）
            //   未販売の階もリネン庫対象階として選択できるようにするため
            List<List<FileProcessor.Room>> allRoomLists = Arrays.asList(
                    cleaningData.mainRooms, cleaningData.annexRooms,
                    cleaningData.brokenRooms, cleaningData.unsoldRooms,
                    cleaningData.preExcludedRooms);
            for (List<FileProcessor.Room> roomList : allRoomLists) {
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
            appendLog(String.format("リネン庫対象階の候補: 本館%d階分, 別館%d階分（未販売階含む）",
                    allMainFloorsForLinen.size(), allAnnexFloorsForLinen.size()));

        } catch (Exception e) {
            totalMainSingleRooms = mainRooms;
            totalAnnexSingleRooms = annexRooms;
            appendLog("警告: 部屋タイプ集計中にエラーが発生しました。全てシングル等として扱います。");
            LOGGER.warning("部屋タイプ集計エラー: " + e.getMessage());
        }

        List<String> staffNamesList = availableStaff.stream()
                .map(s -> s.name)
                .collect(Collectors.toList());

        // ECO配分はCP-SATが自動実施するため、通常室のみを渡す
        NormalRoomDistributionDialog dialog = new NormalRoomDistributionDialog(
                parentFrame,
                totalMainSingleRooms,
                totalMainTwinRooms,
                totalAnnexSingleRooms,
                totalAnnexTwinRooms,
                pointConstraints,
                staffNamesList,
                bathType);

        // ★★追加: 利用可能フロア番号を設定（指定階バリデーション用）
        if (floors != null) {
            Set<Integer> mainFloors = new HashSet<>();
            Set<Integer> annexFloors = new HashSet<>();
            for (AdaptiveRoomOptimizer.FloorInfo fi : floors) {
                if (fi.isMainBuilding) {
                    mainFloors.add(fi.floorNumber);
                } else {
                    annexFloors.add(fi.floorNumber);
                }
            }
            dialog.setAvailableFloors(mainFloors, annexFloors);
        }

        // ★★追加: リネン庫対象階の選択肢（未販売階含む全フロア）を設定
        //   デフォルトは全階。前回選択がある場合はそれを復元する。
        if (!allMainFloorsForLinen.isEmpty() || !allAnnexFloorsForLinen.isEmpty()) {
            dialog.setAllFloorsForLinen(allMainFloorsForLinen, allAnnexFloorsForLinen);
            if (this.lastLinenTargetFloors != null) {
                dialog.setLinenTargetFloors(this.lastLinenTargetFloors);
            }
        }

        // ★★追加: 階別在庫を手動割り当てダイアログへ渡す（階プルダウンの選択肢になる）
        dialog.setManualInventory(this.pendingManualInventory);

        // ★★必須清掃: 選択肢（非ECOの通常清掃部屋）と前回選択を設定
        dialog.setRequiredSelectionRooms(requiredSelectableRooms);
        // ★★指定部屋: 候補（非ECOの通常清掃部屋）を設定
        dialog.setSpecifiableRooms(requiredSelectableRooms);
        dialog.setRequiredCleaningSelection(this.lastRequiredCleaningFloors, this.lastRequiredCleaningRooms);

        // ★★追加: 初回フローでは「スタッフ選択に戻る」ボタンを表示する
        dialog.showBackToStaffSelectionButton();

        dialog.setVisible(true);

        // ★★追加: 「スタッフ選択に戻る」が押されたかを記録
        this.distributionBackRequested = dialog.isBackToStaffSelection();

        if (dialog.getDialogResult()) {
            appendLog("通常清掃部屋の割り振りパターンが設定されました");
            this.lastManualLayout = dialog.getManualLayout();  // ★★追加（未使用なら null）

            // ★★追加: リネン庫対象階を保存し、最適化処理（CP-SAT・後処理）へ反映する
            //   全フロア情報がない場合は null（従来動作）のまま
            this.lastLinenTargetFloors = dialog.getLinenTargetFloors();
            AdaptiveRoomOptimizer.setLinenTargetFloors(this.lastLinenTargetFloors);
            if (this.lastLinenTargetFloors != null) {
                appendLog(String.format("リネン庫対象階: %d階（未販売階を含む選択が可能）",
                        this.lastLinenTargetFloors.size()));
            }

            // ★★必須清掃: 選択を保存し、最適化（CP-SAT）と部屋番号確定へ反映する
            //   設定が空の場合は静的設定がクリアされ従来動作に戻る
            this.lastRequiredCleaningFloors = dialog.getRequiredCleaningFloors();
            this.lastRequiredCleaningRooms = dialog.getRequiredCleaningRooms();
            applyRequiredCleaningSettings(requiredSelectableRooms,
                    this.lastRequiredCleaningFloors, this.lastRequiredCleaningRooms);

            return dialog.getCurrentDistribution();
        } else {
            if (distributionBackRequested) {
                appendLog("通常清掃部屋の割り振り設定からスタッフ選択に戻ります");
            } else {
                appendLog("通常清掃部屋の割り振り設定がキャンセルされました");
            }
            return null;
        }
    }

    /**
     * ★★必須清掃: 必須フロア・必須部屋の設定を静的設定として反映する。
     *
     * - AdaptiveRoomOptimizer.setRequiredCleaningRooms:
     *   部屋番号確定（RoomNumberAssigner）が各フロア内で必須部屋を優先取得し、
     *   連泊救済の入れ替えでも未割り当てへ戻さないために使用する
     * - RoomAssignmentCPSATOptimizer.setRequiredCleaningCounts:
     *   CP-SATが必須部屋ぶんの室数を該当フロアへ必ず配るハード制約に使用する
     *   （本館はタイプ区別なし合計、別館はタイプ別＋ツイン別。ECOは対象外）
     *
     * 設定が空の場合は両方クリアされ、従来動作と完全に同一になる。
     * 「清掃割り当て調整」画面からの再最適化も静的設定を参照するため、同じ必須設定が維持される。
     */
    private void applyRequiredCleaningSettings(List<FileProcessor.Room> selectableRooms,
                                               Set<Integer> requiredFloors,
                                               Set<String> requiredRooms) {
        boolean noFloors = (requiredFloors == null || requiredFloors.isEmpty());
        boolean noRooms = (requiredRooms == null || requiredRooms.isEmpty());
        if (noFloors && noRooms) {
            AdaptiveRoomOptimizer.setRequiredCleaningRooms(null);
            RoomAssignmentCPSATOptimizer.setRequiredCleaningCounts(null, null, null);
            return;
        }

        // 必須フロア上の全部屋＋個別指定部屋を展開し、フロア別必要数を算出
        // ※selectableRooms は非ECOの通常清掃部屋のみ（ECOは必須清掃の対象外）
        Set<String> effectiveRooms = new HashSet<>();
        Map<Integer, Integer> mainNormalByFloor = new HashMap<>();
        Map<Integer, Map<String, Integer>> annexSinglesByFloorType = new HashMap<>();
        Map<Integer, Integer> annexTwinsByFloor = new HashMap<>();

        for (FileProcessor.Room room : selectableRooms) {
            boolean required = requiredFloors.contains(room.floor)
                    || requiredRooms.contains(room.roomNumber);
            if (!required) continue;

            effectiveRooms.add(room.roomNumber);
            if ("別館".equals(room.building)) {
                // 部屋タイプは FileProcessor.determineRoomType で正規化済み（別館ツイン="T"）
                if ("T".equals(room.roomType)) {
                    annexTwinsByFloor.merge(room.floor, 1, Integer::sum);
                } else {
                    annexSinglesByFloorType
                            .computeIfAbsent(room.floor, k -> new HashMap<>())
                            .merge(room.roomType, 1, Integer::sum);
                }
            } else {
                // 本館はツイン統合によりタイプ区別なしの合計で扱う
                mainNormalByFloor.merge(room.floor, 1, Integer::sum);
            }
        }

        AdaptiveRoomOptimizer.setRequiredCleaningRooms(effectiveRooms);
        RoomAssignmentCPSATOptimizer.setRequiredCleaningCounts(
                mainNormalByFloor, annexSinglesByFloorType, annexTwinsByFloor);

        appendLog(String.format("必須清掃設定: 必須フロア%d階分・必須部屋合計%d室を割り振りに反映します",
                requiredFloors.size(), effectiveRooms.size()));
        if (lastManualLayout != null && !lastManualLayout.isEmpty()) {
            appendLog("※階別の手動割り当てが優先されるため、必須清掃設定は部屋番号確定時の優先取得のみに使用されます");
        }
    }

    /**
     * ★新規追加: 担当者変更ダイアログ
     * 在籍スタッフ全員をチェックボックス一覧で表示し、選択されたスタッフのリストを返す。
     * ★変更: 初期チェックは currentSelection（現在選択中のスタッフ）に含まれる人を ON にする。
     *         currentSelection が null/空なら全て未チェックになる。
     * キャンセル時はnullを返す。0人でOK押下時は警告を表示し、ダイアログは閉じない。
     */
    private List<FileProcessor.Staff> showStaffSelectionDialog(java.awt.Window parent,
                                                               List<FileProcessor.Staff> currentSelection) {
        if (selectedShiftFile == null) {
            JOptionPane.showMessageDialog(parent,
                    "シフトファイルが選択されていません。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return null;
        }

        // 在籍スタッフ全員を読み込み（シフト値は問わない）
        final List<FileProcessor.Staff> enrolledStaff =
                FileProcessor.getAllEnrolledStaff(selectedShiftFile);

        if (enrolledStaff.isEmpty()) {
            JOptionPane.showMessageDialog(parent,
                    "在籍スタッフが見つかりませんでした。",
                    "エラー", JOptionPane.ERROR_MESSAGE);
            return null;
        }

        // 親ウィンドウに応じてJDialogを生成
        final JDialog dialog;
        if (parent instanceof Frame) {
            dialog = new JDialog((Frame) parent, "担当者変更", true);
        } else if (parent instanceof Dialog) {
            dialog = new JDialog((Dialog) parent, "担当者変更", true);
        } else {
            dialog = new JDialog((Frame) null, "担当者変更", true);
        }
        dialog.setLayout(new BorderLayout());
        dialog.setSize(420, 700);
        dialog.setLocationRelativeTo(parent);

        // 説明パネル
        JPanel infoPanel = new JPanel(new GridLayout(2, 1));
        infoPanel.setBorder(BorderFactory.createTitledBorder("担当者選択"));
        infoPanel.add(new JLabel(" 担当するスタッフにチェックを入れてください"));
        infoPanel.add(new JLabel(" 在籍スタッフ: " + enrolledStaff.size() + "名"));

        // チェックボックス一覧（★変更: 現在選択中のスタッフを初期チェック）
        JPanel checkPanel = new JPanel();
        checkPanel.setLayout(new BoxLayout(checkPanel, BoxLayout.Y_AXIS));
        checkPanel.setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 10));

        // ★追加: 現在選択中スタッフのid集合（初期チェック判定用）。null/空なら全て未チェック。
        final java.util.Set<String> selectedIds = new java.util.HashSet<>();
        if (currentSelection != null) {
            for (FileProcessor.Staff s : currentSelection) {
                selectedIds.add(s.id);
            }
        }

        final List<JCheckBox> checkBoxes = new ArrayList<>();
        for (FileProcessor.Staff staff : enrolledStaff) {
            JCheckBox cb = new JCheckBox(staff.name);
            cb.setFont(cb.getFont().deriveFont(16f)); // 読みやすさのため文字を拡大
            cb.setSelected(selectedIds.contains(staff.id)); // ★変更: 現在選択中ならON
            checkBoxes.add(cb);
            checkPanel.add(cb);
        }

        JScrollPane scrollPane = new JScrollPane(checkPanel);
        scrollPane.getVerticalScrollBar().setUnitIncrement(16);

        // ボタンパネル
        JPanel buttonPanel = new JPanel(new FlowLayout());

        // OK結果の格納用（キャンセル時は空のまま、OK時に選択分が入る）
        final List<FileProcessor.Staff> result = new ArrayList<>();

        // ★追加: 全てのチェックを外すボタン
        JButton uncheckAllButton = new JButton("全て外す");
        uncheckAllButton.addActionListener(e -> {
            for (JCheckBox cb : checkBoxes) {
                cb.setSelected(false);
            }
        });

        JButton okButton = new JButton("OK");
        okButton.addActionListener(e -> {
            List<FileProcessor.Staff> selected = new ArrayList<>();
            for (int i = 0; i < checkBoxes.size(); i++) {
                if (checkBoxes.get(i).isSelected()) {
                    selected.add(enrolledStaff.get(i));
                }
            }
            if (selected.isEmpty()) {
                // 仕様: 0人で警告を出してダイアログは閉じない
                JOptionPane.showMessageDialog(dialog,
                        "1人以上選択してください。",
                        "警告", JOptionPane.WARNING_MESSAGE);
                return;
            }
            result.clear();
            result.addAll(selected);
            dialog.dispose();
        });

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> dialog.dispose());

        buttonPanel.add(uncheckAllButton);
        buttonPanel.add(okButton);
        buttonPanel.add(cancelButton);

        dialog.add(infoPanel, BorderLayout.NORTH);
        dialog.add(scrollPane, BorderLayout.CENTER);
        dialog.add(buttonPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);

        // resultが空 = キャンセル、それ以外 = OK確定
        return result.isEmpty() ? null : result;
    }

    /**
     * ★修正: ポイント制限・大浴場清掃スタッフ選択(制限値入力エラー修正版)
     */
    private List<StaffPointConstraint> selectStaffPointConstraintsWithBathCleaning(
            List<FileProcessor.Staff> availableStaff, AdaptiveRoomOptimizer.BathCleaningType bathType,
            List<StaffPointConstraint> previousConstraints) {  // ★★追加: 前回設定（初回はnull）
        List<StaffPointConstraint> constraints = new ArrayList<>();

        JDialog dialog = new JDialog(parentFrame, "ポイント制限・大浴場清掃・備品発注設定", true);
        dialog.setLayout(new BorderLayout());
        dialog.setSize(1100, 800);
        dialog.setLocationRelativeTo(parentFrame);

        JPanel infoPanel = new JPanel(new GridLayout(6, 1));
        infoPanel.setBorder(BorderFactory.createTitledBorder("設定方法"));
        infoPanel.add(new JLabel("• 制限タイプ:「制限なし」、「部屋数制限」、「業者」から選択"));
        infoPanel.add(new JLabel("• 部屋数制限:正の数値(例:18 = 最大18部屋まで)"));
        infoPanel.add(new JLabel("• 業者:最小-最大(例:20-25 = 20から25部屋)"));
        infoPanel.add(new JLabel("• 建物指定:「両方」、「本館のみ」、「別館のみ」から選択"));
        infoPanel.add(new JLabel("• 大浴場清掃:チェックを入れて下さい"));
        infoPanel.add(new JLabel("• 備品発注:チェックを入れて下さい(大浴場清掃とは併用不可。通常清掃から-6室)"));

        JPanel staffPanel = new JPanel(new BorderLayout());
        staffPanel.setBorder(BorderFactory.createTitledBorder("当日スタッフ数 : (" + availableStaff.size() + "名)"));

        String[] columnNames = {"スタッフ名", "制限タイプ", "制限値", "建物指定", "大浴場清掃", "備品発注", "設定状況"};
        DefaultTableModel tableModel = new DefaultTableModel(columnNames, 0);

        for (FileProcessor.Staff staff : availableStaff) {
            Object[] row = {staff.name, "制限なし", "", "両方", false, false, "未設定"};
            tableModel.addRow(row);
        }

        // ★★追加: 「スタッフ選択に戻る」で戻ってきた場合、前回設定をスタッフ名で照合して復元
        //   previousConstraints に含まれないスタッフ（前回すべて初期値だった人・新規追加された人）は初期値のまま
        if (previousConstraints != null) {
            for (int i = 0; i < tableModel.getRowCount(); i++) {
                String rowStaffName = (String) tableModel.getValueAt(i, 0);
                for (StaffPointConstraint prev : previousConstraints) {
                    if (!prev.staffName.equals(rowStaffName)) {
                        continue;
                    }
                    String constraintTypeText;
                    String constraintValueText = "";
                    String statusText;

                    if (prev.constraintType == StaffPointConstraint.ConstraintType.UPPER_LIMIT) {
                        constraintTypeText = "部屋数制限";
                        constraintValueText = String.valueOf(prev.upperLimit);
                        statusText = "設定済み(部屋数制限" + prev.upperLimit + "P)";
                    } else if (prev.constraintType == StaffPointConstraint.ConstraintType.LOWER_RANGE) {
                        constraintTypeText = "業者";
                        constraintValueText = prev.lowerMinLimit + "〜" + prev.lowerMaxLimit;
                        statusText = "設定済み(業者" + prev.lowerMinLimit + "〜" + prev.lowerMaxLimit + "P)";
                    } else {
                        constraintTypeText = "制限なし";
                        statusText = prev.isBathCleaningStaff ? "大浴場清掃担当"
                                : (prev.isSuppliesOrderStaff ? "備品発注担当" : "制限なし");
                    }

                    tableModel.setValueAt(constraintTypeText, i, 1);
                    tableModel.setValueAt(constraintValueText, i, 2);
                    tableModel.setValueAt(prev.buildingAssignment.displayName, i, 3);
                    tableModel.setValueAt(prev.isBathCleaningStaff, i, 4);
                    tableModel.setValueAt(prev.isSuppliesOrderStaff, i, 5);
                    tableModel.setValueAt(statusText, i, 6);
                    break;
                }
            }
        }

        JTable table = new JTable(tableModel);
        table.getSelectionModel().setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // 読みやすさのため表の文字・行の高さを拡大
        Font tableFont = table.getFont().deriveFont(16f);
        table.setFont(tableFont);
        table.setRowHeight(28);
        table.getTableHeader().setFont(tableFont);

        String[] constraintTypes = {"制限なし", "部屋数制限", "業者"};
        JComboBox<String> constraintCombo = new JComboBox<>(constraintTypes);
        constraintCombo.setFont(tableFont);
        table.getColumnModel().getColumn(1).setCellEditor(new DefaultCellEditor(constraintCombo));

        String[] buildings = {"両方", "本館のみ", "別館のみ"};
        JComboBox<String> buildingCombo = new JComboBox<>(buildings);
        buildingCombo.setFont(tableFont);
        table.getColumnModel().getColumn(3).setCellEditor(new DefaultCellEditor(buildingCombo));

        table.getColumnModel().getColumn(4).setCellRenderer(new TableCellRenderer() {
            private final JCheckBox checkBox = new JCheckBox();

            @Override
            public Component getTableCellRendererComponent(JTable table, Object value,
                                                           boolean isSelected, boolean hasFocus, int row, int column) {
                checkBox.setSelected(value != null && (Boolean) value);
                checkBox.setHorizontalAlignment(JLabel.CENTER);

                if (isSelected) {
                    checkBox.setBackground(table.getSelectionBackground());
                } else {
                    checkBox.setBackground(table.getBackground());
                }
                checkBox.setOpaque(true);

                return checkBox;
            }
        });

        table.getColumnModel().getColumn(4).setCellEditor(new DefaultCellEditor(new JCheckBox()) {
            @Override
            public boolean stopCellEditing() {
                boolean selected = (Boolean) getCellEditorValue();
                int editingRow = table.getEditingRow();

                if (editingRow >= 0) {
                    if (selected) {
                        // ★大浴場清掃と備品発注は排他: 備品発注をオフにする
                        tableModel.setValueAt(false, editingRow, 5);
                        tableModel.setValueAt("大浴場清掃担当", editingRow, 6);
                        tableModel.setValueAt("本館のみ", editingRow, 3);
                    } else {
                        String constraintType = (String) tableModel.getValueAt(editingRow, 1);
                        if ("制限なし".equals(constraintType)) {
                            boolean isSupplies = Boolean.TRUE.equals(tableModel.getValueAt(editingRow, 5));
                            tableModel.setValueAt(isSupplies ? "備品発注担当" : "制限なし", editingRow, 6);
                        }
                        tableModel.setValueAt("両方", editingRow, 3);
                    }
                }

                return super.stopCellEditing();
            }
        });

        // ★追加: 備品発注チェックボックス列（インデックス5）のレンダラー
        table.getColumnModel().getColumn(5).setCellRenderer(new TableCellRenderer() {
            private final JCheckBox checkBox = new JCheckBox();

            @Override
            public Component getTableCellRendererComponent(JTable table, Object value,
                                                           boolean isSelected, boolean hasFocus, int row, int column) {
                checkBox.setSelected(value != null && (Boolean) value);
                checkBox.setHorizontalAlignment(JLabel.CENTER);

                if (isSelected) {
                    checkBox.setBackground(table.getSelectionBackground());
                } else {
                    checkBox.setBackground(table.getBackground());
                }
                checkBox.setOpaque(true);

                return checkBox;
            }
        });

        // ★追加: 備品発注チェックボックス列（インデックス5）のエディター
        table.getColumnModel().getColumn(5).setCellEditor(new DefaultCellEditor(new JCheckBox()) {
            @Override
            public boolean stopCellEditing() {
                boolean selected = (Boolean) getCellEditorValue();
                int editingRow = table.getEditingRow();

                if (editingRow >= 0) {
                    if (selected) {
                        // ★大浴場清掃と備品発注は排他: 大浴場清掃をオフにする
                        tableModel.setValueAt(false, editingRow, 4);
                        tableModel.setValueAt("備品発注担当", editingRow, 6);
                        // ★★変更: 備品発注ON時は建物指定を「本館のみ」に自動切り替え（大浴場清掃と同じ挙動）
                        tableModel.setValueAt("本館のみ", editingRow, 3);
                    } else {
                        String constraintType = (String) tableModel.getValueAt(editingRow, 1);
                        if ("制限なし".equals(constraintType)) {
                            tableModel.setValueAt("制限なし", editingRow, 6);
                        }
                        // ★★追加: 備品発注OFF時は建物指定を「両方」に戻す（大浴場清掃と同じ挙動）
                        tableModel.setValueAt("両方", editingRow, 3);
                    }
                }

                return super.stopCellEditing();
            }
        });

        table.getColumnModel().getColumn(2).setCellEditor(new DefaultCellEditor(new JTextField()) {
            private int editingRow = -1;

            @Override
            public Component getTableCellEditorComponent(JTable table, Object value,
                                                         boolean isSelected, int row, int column) {
                editingRow = row;
                return super.getTableCellEditorComponent(table, value, isSelected, row, column);
            }

            @Override
            public boolean stopCellEditing() {
                String value = (String) getCellEditorValue();

                if (editingRow >= 0 && editingRow < tableModel.getRowCount()) {
                    String constraintType = (String) tableModel.getValueAt(editingRow, 1);

                    if (!value.trim().isEmpty()) {
                        try {
                            if ("部屋数制限".equals(constraintType)) {
                                double limit = Double.parseDouble(value.trim());
                                if (limit > 0) {
                                    tableModel.setValueAt("設定済み(部屋数制限" + limit + "P)", editingRow, 6);
                                } else {
                                    tableModel.setValueAt("正の数値を入力してください", editingRow, 6);
                                }
                            } else if ("業者".equals(constraintType)) {
                                if (value.contains("〜") || value.contains("-") || value.contains("~")) {
                                    String[] parts;
                                    if (value.contains("〜")) {
                                        parts = value.split("〜");
                                    } else if (value.contains("~")) {
                                        parts = value.split("~");
                                    } else {
                                        parts = value.split("-");
                                    }

                                    if (parts.length == 2) {
                                        double min = Double.parseDouble(parts[0].trim());
                                        double max = Double.parseDouble(parts[1].trim());
                                        if (min > 0 && max > min) {
                                            tableModel.setValueAt("設定済み(業者" + min + "〜" + max + "P)", editingRow, 6);
                                        } else {
                                            tableModel.setValueAt("最小値 < 最大値で入力してください", editingRow, 6);
                                        }
                                    } else {
                                        tableModel.setValueAt("範囲形式で入力してください(例:20.0〜25.0)", editingRow, 6);
                                    }
                                } else {
                                    tableModel.setValueAt("範囲形式で入力してください(例:20.0〜25.0)", editingRow, 6);
                                }
                            }
                        } catch (NumberFormatException e) {
                            tableModel.setValueAt("数値エラー", editingRow, 6);
                        }
                    } else if ("制限なし".equals(constraintType)) {
                        boolean isBathStaff = Boolean.TRUE.equals(tableModel.getValueAt(editingRow, 4));
                        boolean isSupplies = Boolean.TRUE.equals(tableModel.getValueAt(editingRow, 5));
                        String status = isBathStaff ? "大浴場清掃担当" : (isSupplies ? "備品発注担当" : "制限なし");
                        tableModel.setValueAt(status, editingRow, 6);
                    }
                }

                return super.stopCellEditing();
            }
        });

        JScrollPane scrollPane = new JScrollPane(table);
        staffPanel.add(scrollPane, BorderLayout.CENTER);

        JPanel buttonPanel = new JPanel(new FlowLayout());

        AtomicBoolean confirmed = new AtomicBoolean(false);

        // ★新規追加: 担当者変更ボタン（在籍スタッフから手動で選び直し）
        JButton staffChangeButton = new JButton("担当者変更");
        staffChangeButton.addActionListener(e -> {
            List<FileProcessor.Staff> newStaff = showStaffSelectionDialog(dialog, availableStaff);
            if (newStaff == null) {
                // キャンセルされた、またはエラー時は何もしない（既存のスタッフリストを維持）
                return;
            }

            // availableStaffをインプレース更新（参照は維持したまま中身を入れ替える）
            availableStaff.clear();
            availableStaff.addAll(newStaff);

            // テーブルを再構築（全行クリア → 新スタッフで再構築、設定はすべてリセット）
            tableModel.setRowCount(0);
            for (FileProcessor.Staff staff : availableStaff) {
                Object[] row = {staff.name, "制限なし", "", "両方", false, false, "未設定"};
                tableModel.addRow(row);
            }

            // タイトルバーの人数表示を更新
            staffPanel.setBorder(BorderFactory.createTitledBorder(
                    "当日スタッフ数 : (" + availableStaff.size() + "名)"));
            staffPanel.repaint();

            appendLog("担当者を変更しました: " + availableStaff.size() + "名");
        });

        JButton okButton = new JButton("設定完了");
        okButton.addActionListener(e -> {
            confirmed.set(true);
            dialog.dispose();
        });

        JButton cancelButton = new JButton("キャンセル");
        cancelButton.addActionListener(e -> dialog.dispose());

        buttonPanel.add(staffChangeButton);
        buttonPanel.add(okButton);
        buttonPanel.add(cancelButton);

        dialog.add(infoPanel, BorderLayout.NORTH);
        dialog.add(staffPanel, BorderLayout.CENTER);
        dialog.add(buttonPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);

        if (confirmed.get()) {
            // ★追加: 手動選択(設定完了)の結果を元のシフト表へ反映
            //   選択=空欄 / 非選択かつ空欄="/" / 非選択かつ文字あり=維持
            if (selectedShiftFile != null && selectedDate != null) {
                try {
                    boolean applied = FileProcessor.applyManualSelectionToShiftFile(
                            selectedShiftFile, selectedDate, availableStaff);
                    if (applied) {
                        appendLog("シフト表へ担当者選択を反映しました（選択=空欄／非選択='/'／記入済みは維持）。");
                    } else {
                        appendLog("対象日の列が見つからなかったため、シフト表への反映を中止しました。");
                    }
                } catch (Exception ex) {
                    appendLog("シフト表への反映に失敗しました: " + ex.getMessage());
                    JOptionPane.showMessageDialog(this,
                            "シフト表への反映に失敗しました。\n" +
                                    "ファイルがExcel等で開かれていないかご確認ください。\n\n" + ex.getMessage(),
                            "反映エラー", JOptionPane.ERROR_MESSAGE);
                }
            }

            for (int i = 0; i < tableModel.getRowCount(); i++) {
                String staffName = (String) tableModel.getValueAt(i, 0);
                String constraintType = (String) tableModel.getValueAt(i, 1);
                String constraintValue = (String) tableModel.getValueAt(i, 2);
                String buildingType = (String) tableModel.getValueAt(i, 3);
                Boolean isBathCleaning = (Boolean) tableModel.getValueAt(i, 4);
                Boolean isSuppliesOrder = (Boolean) tableModel.getValueAt(i, 5);

                if ((!"制限なし".equals(constraintType) && constraintValue != null && !constraintValue.trim().isEmpty()) ||
                        (isBathCleaning != null && isBathCleaning) ||
                        (isSuppliesOrder != null && isSuppliesOrder) ||
                        !"両方".equals(buildingType)) {

                    try {
                        String staffId = availableStaff.stream()
                                .filter(s -> s.name.equals(staffName))
                                .map(s -> s.id)
                                .findFirst()
                                .orElse(staffName);

                        StaffPointConstraint.ConstraintType cType;
                        StaffPointConstraint.BuildingAssignment bType;
                        double upperLimit = 0;
                        double lowerMin = 0;
                        double lowerMax = 0;

                        if ("部屋数制限".equals(constraintType)) {
                            cType = StaffPointConstraint.ConstraintType.UPPER_LIMIT;
                            upperLimit = Double.parseDouble(constraintValue.trim());
                        } else if ("業者".equals(constraintType)) {
                            cType = StaffPointConstraint.ConstraintType.LOWER_RANGE;
                            String[] parts;
                            if (constraintValue.contains("〜")) {
                                parts = constraintValue.split("〜");
                            } else if (constraintValue.contains("~")) {
                                parts = constraintValue.split("~");
                            } else {
                                parts = constraintValue.split("-");
                            }
                            lowerMin = Double.parseDouble(parts[0].trim());
                            lowerMax = Double.parseDouble(parts[1].trim());
                        } else {
                            cType = StaffPointConstraint.ConstraintType.NONE;
                        }

                        if ("本館のみ".equals(buildingType)) {
                            bType = StaffPointConstraint.BuildingAssignment.MAIN_ONLY;
                        } else if ("別館のみ".equals(buildingType)) {
                            bType = StaffPointConstraint.BuildingAssignment.ANNEX_ONLY;
                        } else {
                            bType = StaffPointConstraint.BuildingAssignment.BOTH;
                        }

                        boolean bathCleaningFlag = isBathCleaning != null && isBathCleaning;
                        boolean suppliesOrderFlag = isSuppliesOrder != null && isSuppliesOrder;
                        // ★大浴場清掃と備品発注は排他（UIで制御済みだが念のため大浴場優先）
                        if (bathCleaningFlag) {
                            suppliesOrderFlag = false;
                        }

                        StaffPointConstraint constraint = new StaffPointConstraint(
                                staffId, staffName, cType, bType, upperLimit, lowerMin, lowerMax,
                                bathCleaningFlag, suppliesOrderFlag);
                        constraints.add(constraint);

                    } catch (NumberFormatException e) {
                        System.err.println("制限値解析エラー: " + staffName + " - " + constraintValue);
                    }
                }
            }
        }

        return constraints;
    }

    private AdaptiveRoomOptimizer.AdaptiveLoadConfig createAdaptiveConfigWithPointConstraints(
            List<FileProcessor.Staff> availableStaff,
            int totalRooms,
            int mainBuildingRooms,
            int annexBuildingRooms,
            AdaptiveRoomOptimizer.BathCleaningType bathType,
            List<StaffPointConstraint> pointConstraints) {

        return AdaptiveRoomOptimizer.AdaptiveLoadConfig.createAdaptiveConfigWithBathSelection(
                availableStaff,
                totalRooms,
                mainBuildingRooms,
                annexBuildingRooms,
                bathType,
                pointConstraints,
                null);  // roomDistributionなし（ECOはCP-SATが自動配分）
    }

    private AdaptiveRoomOptimizer.BathCleaningType selectBathCleaningType() {
        String[] options = {
                AdaptiveRoomOptimizer.BathCleaningType.NONE.displayName,
                AdaptiveRoomOptimizer.BathCleaningType.NORMAL.displayName,
                AdaptiveRoomOptimizer.BathCleaningType.WITH_DRAINING.displayName
        };

        int choice = JOptionPane.showOptionDialog(
                this,
                "今日は?:",
                "大浴場清掃設定",
                JOptionPane.DEFAULT_OPTION,
                JOptionPane.QUESTION_MESSAGE,
                null,
                options,
                options[1]
        );

        switch (choice) {
            case 0: return AdaptiveRoomOptimizer.BathCleaningType.NONE;
            case 2: return AdaptiveRoomOptimizer.BathCleaningType.WITH_DRAINING;
            default: return AdaptiveRoomOptimizer.BathCleaningType.NORMAL;
        }
    }

    private List<AdaptiveRoomOptimizer.FloorInfo> buildFloorInfo(FileProcessor.CleaningData cleaningData) {
        Map<Integer, Map<String, Integer>> floorData = new HashMap<>();
        Map<Integer, Integer> ecoData = new HashMap<>();
        Map<Integer, Boolean> buildingData = new HashMap<>();
        Map<Integer, Integer> checkoutData = new HashMap<>();  // ★追加: アウト清掃(status=2)室数
        Map<Integer, Integer> stayoverData = new HashMap<>();  // ★追加: 連泊(status=3)室数

        // ★修正: 本館（エコ部屋を roomCounts から除外）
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
                // エコ部屋は ecoData のみにカウント
                ecoData.merge(floor, 1, Integer::sum);
            } else {
                // 通常清掃の部屋のみ roomCounts に追加
                floorData.computeIfAbsent(floor, k -> new HashMap<>())
                        .merge(room.roomType, 1, Integer::sum);
            }
        }

        // ★修正: 別館（エコ部屋を roomCounts から除外）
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
                // エコ部屋は ecoData のみにカウント
                ecoData.merge(floor, 1, Integer::sum);
            } else {
                // 通常清掃の部屋のみ roomCounts に追加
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

        // ★追加: エコ部屋のみのフロアも追加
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

    private void viewResults(ActionEvent e) {
        if (lastResult == null) {
            JOptionPane.showMessageDialog(this, "表示する結果がありません。", "エラー", JOptionPane.ERROR_MESSAGE);
            return;
        }

        AssignmentEditorGUI.showEditor(lastResult);
    }

    private void appendLog(String message) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(message + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    /**
     * ★未割り当て表示: 未割り当てに残った部屋を処理ログに表示する
     */
    private void appendUnassignedRoomsLog(List<FileProcessor.Room> unassignedRooms) {
        if (unassignedRooms.isEmpty()) {
            appendLog("未割り当て部屋: なし（全部屋割り当て済み）");
            return;
        }
        appendLog("【未割り当て部屋】" + unassignedRooms.size() + "室が未割り当てです:");
        for (FileProcessor.Room room : unassignedRooms) {
            appendLog("  " + room.toString());
        }
        appendLog("  ※調整画面の「未割り当て」ボタンから手動で割り当てできます。");
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception e) {
                // デフォルトのルック&フィールを使用
            }

            new RoomAssignmentApplication().setVisible(true);
        });
    }
}