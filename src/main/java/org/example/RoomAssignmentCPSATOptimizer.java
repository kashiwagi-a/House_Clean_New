package org.example;

import com.google.ortools.sat.*;
import java.util.*;
import java.util.logging.Logger;

/**
 * CP-SATソルバーを使用した部屋割り振り最適化
 * ★修正版: 未割当部屋対応
 * - 完全解が見つからない場合も処理を継続
 * - 未割当部屋を返却し、手動割り振りを可能にする
 * - 均等性評価を削除してシンプル化
 * 処理フロー:
 * 0. 大浴清掃スタッフ: フロア単位ラウンドロビン（データ順序維持）
 * 1. ツイン割り振り（複数解を列挙）
 * 2. シングル等割り振り（複数解を列挙）
 * 3. ECO割り振り
 * 4. 未割当部屋を計算して返却
 */
public class RoomAssignmentCPSATOptimizer {
    private static final Logger LOGGER = Logger.getLogger(RoomAssignmentCPSATOptimizer.class.getName());

    // ★追加: 進捗リスナー（GUIへのログ転送用）
    private static volatile java.util.function.Consumer<String> progressListener;
    private static java.util.logging.Handler progressHandler;

    public static void setProgressListener(java.util.function.Consumer<String> listener) {
        // 既存のハンドラを除去
        if (progressHandler != null) {
            LOGGER.removeHandler(progressHandler);
            progressHandler = null;
        }

        progressListener = listener;

        // リスナーが設定された場合、LOGGERにハンドラを追加してGUIに転送
        if (listener != null) {
            progressHandler = new java.util.logging.Handler() {
                @Override
                public void publish(java.util.logging.LogRecord record) {
                    java.util.function.Consumer<String> l = progressListener;
                    if (l != null) {
                        l.accept(record.getMessage());
                    }
                }
                @Override public void flush() {}
                @Override public void close() throws SecurityException {}
            };
            progressHandler.setLevel(java.util.logging.Level.ALL);
            LOGGER.addHandler(progressHandler);
        }
    }

    // ★追加: 複数解の最大数（ユーザーに表示する解の数）
    public static final int MAX_SOLUTIONS_TO_KEEP = 7;

    // フロアあたりの最大スタッフ数（初期値と上限）
    private static final int INITIAL_MAX_STAFF_PER_FLOOR = 2;
    private static final int MAX_STAFF_PER_FLOOR_LIMIT   = 4;

    // ================================================================
    // ★★必須清掃: 「必ず割り振る部屋・フロア」のフロア別必要数（ハード制約用）
    // RoomAssignmentApplication が「必須清掃設定」から算出して設定する。
    // null または空 = 制約なし（従来動作と完全に同一）。
    // フロアキーは内部値（別館=実階+20、FloorInfo.floorNumber と一致）。
    // ・本館: タイプ区別なしの通常清掃（非ECO）必要数（本館ツイン統合に合わせる）
    // ・別館: 正規化タイプ別（S/D/FD等）の必要数 ＋ ツイン("T")必要数
    // ECO部屋は対象外（ECOは従来どおりソフト制約で全室埋めを目指す）。
    // ================================================================
    private static Map<Integer, Integer> requiredMainNormalByFloor = null;
    private static Map<Integer, Map<String, Integer>> requiredAnnexSinglesByFloorType = null;
    private static Map<Integer, Integer> requiredAnnexTwinsByFloor = null;

    /**
     * ★★必須清掃: フロア別必要数を設定する（全てnull/空で従来動作に戻る）。
     * 処理実行のたびに RoomAssignmentApplication が現在の設定で上書きする。
     */
    public static void setRequiredCleaningCounts(
            Map<Integer, Integer> mainNormalByFloor,
            Map<Integer, Map<String, Integer>> annexSinglesByFloorType,
            Map<Integer, Integer> annexTwinsByFloor) {

        requiredMainNormalByFloor = (mainNormalByFloor != null && !mainNormalByFloor.isEmpty())
                ? new HashMap<>(mainNormalByFloor) : null;

        if (annexSinglesByFloorType != null && !annexSinglesByFloorType.isEmpty()) {
            Map<Integer, Map<String, Integer>> copy = new HashMap<>();
            for (Map.Entry<Integer, Map<String, Integer>> en : annexSinglesByFloorType.entrySet()) {
                copy.put(en.getKey(), new HashMap<>(en.getValue()));
            }
            requiredAnnexSinglesByFloorType = copy;
        } else {
            requiredAnnexSinglesByFloorType = null;
        }

        requiredAnnexTwinsByFloor = (annexTwinsByFloor != null && !annexTwinsByFloor.isEmpty())
                ? new HashMap<>(annexTwinsByFloor) : null;
    }

    /**
     * 段階的緩和設定クラス
     * 完全解が見つからない場合に段階的に制約を緩和するための設定を保持する。
     * 本館の緩和ステップ:
     *   Step1:   制約なし（1フロア4人制限のみ、業者上限3フロア）
     *   Step1_5: 業者フロア上限を4に緩和
     *   Step2:   大浴清掃スタッフの1フロア制限を解除（→2フロアまで許可）
     *   Step3:   通常スタッフのうち1人だけ3フロアまで許可（最終手段）
     * 別館の緩和ステップ:
     *   Step1:   制約なし（1フロア4人制限のみ、業者上限3フロア）
     *   Step1_5: 業者フロア上限を4に緩和
     *   Step2:   通常スタッフのうち1人だけ3フロアまで許可（最終手段）
     */
    private static class RelaxationConfig {
        /** 業者・リライアンスのフロア上限（通常3、緩和時4） */
        final int vendorMaxFloors;
        /** 大浴清掃スタッフの1フロア制限を解除するか（本館Step2以降） */
        final boolean releaseBathFloorLimit;
        /** 通常スタッフのうち1人だけ3フロアまで許可するか（最終手段） */
        final boolean allowOneStaffThreeFloors;
        /** ★Step1_7: 大浴清掃スタッフの2フロア目をECO専用に限定するか（通常清掃部屋は1フロアのみ） */
        final boolean bathSecondFloorEcoOnly;

        static final RelaxationConfig STEP1       = new RelaxationConfig(3, false, false);
        static final RelaxationConfig STEP1_5     = new RelaxationConfig(4, false, false);
        // ★Step1_7: 大浴2フロア許可、ただし2フロア目はECO専用（Step2の前段）
        static final RelaxationConfig STEP1_7_MAIN = new RelaxationConfig(4, true, false, true);
        static final RelaxationConfig STEP2_MAIN  = new RelaxationConfig(4, true,  false);
        static final RelaxationConfig STEP3_MAIN  = new RelaxationConfig(4, true,  true);
        static final RelaxationConfig STEP2_ANNEX = new RelaxationConfig(4, false, true);
        // ★追加: 業者フロア上限を5に拡張する最終ステップ
        static final RelaxationConfig STEP4_MAIN  = new RelaxationConfig(5, true,  true);
        static final RelaxationConfig STEP3_ANNEX = new RelaxationConfig(5, false, true);

        RelaxationConfig(int vendorMaxFloors, boolean releaseBathFloorLimit, boolean allowOneStaffThreeFloors) {
            this(vendorMaxFloors, releaseBathFloorLimit, allowOneStaffThreeFloors, false);
        }

        RelaxationConfig(int vendorMaxFloors, boolean releaseBathFloorLimit, boolean allowOneStaffThreeFloors,
                         boolean bathSecondFloorEcoOnly) {
            this.vendorMaxFloors           = vendorMaxFloors;
            this.releaseBathFloorLimit     = releaseBathFloorLimit;
            this.allowOneStaffThreeFloors  = allowOneStaffThreeFloors;
            this.bathSecondFloorEcoOnly    = bathSecondFloorEcoOnly;
        }

        @Override
        public String toString() {
            if (bathSecondFloorEcoOnly)
                return "Step1_7(大浴2F目ECO専用)";
            if (vendorMaxFloors == 3 && !releaseBathFloorLimit && !allowOneStaffThreeFloors)
                return "Step1(業者3F制限)";
            if (vendorMaxFloors == 4 && !releaseBathFloorLimit && !allowOneStaffThreeFloors)
                return "Step1_5(業者4F緩和)";
            if (vendorMaxFloors == 4 && releaseBathFloorLimit  && !allowOneStaffThreeFloors)
                return "Step2(大浴制限解除)";
            if (vendorMaxFloors == 4 && releaseBathFloorLimit  &&  allowOneStaffThreeFloors)
                return "Step3(1人3フロア許可+大浴制限解除)";
            // ★追加: 業者5フロア緩和ステップのラベル
            if (vendorMaxFloors == 5 && releaseBathFloorLimit  &&  allowOneStaffThreeFloors)
                return "Step4(業者5F緩和+大浴制限解除+1人3フロア許可)";
            if (vendorMaxFloors == 5 && !releaseBathFloorLimit &&  allowOneStaffThreeFloors)
                return "Step3別館(業者5F緩和+1人3フロア許可)";
            return "Step2別館(1人3フロア許可)";
        }
    }

    static {
        com.google.ortools.Loader.loadNativeLibraries();
    }

    // ツイン判定
    // ★★★本館ツイン統合: 本館はツイン区別を廃止したため常に false を返す。
    // これにより本館のツイン部屋('T')は、変数生成・シングル供給制約・目標制約・解の抽出の
    // すべてで通常部屋（xVars）として扱われ、本館のツイン変数(twinVars)・ツイン供給制約・
    // ツイン目標制約は生成されない（各使用箇所は isMain との AND 条件のため別館には影響しない）。
    // 本館ツインの実際の割り当ては部屋番号割り振り段階（RoomNumberAssigner）で
    // 部屋番号順に自然に決まり、「1人1部屋まで」に正規化される。
    // ★除外タイプ: 除外タイプの部屋を1室割り振るごとのペナルティ
    //   通常室・ECOを全室埋めること（重み1000・100）を優先し、守れない場合は除外を緩める。
    private static final int EXCLUDED_TYPE_WEIGHT = 90;

    private static boolean isMainTwin(String roomType) {
        return false;
    }

    private static boolean isAnnexTwin(String roomType) {
        return "T".equals(roomType) || "TW".equals(roomType) || "ツイン".equals(roomType);
    }

    // ================================================================
    // 未割当部屋クラス
    // ================================================================

    /**
     * フロアごとの未割当情報
     */
    public static class FloorUnassigned {
        public final int floorNumber;
        public final boolean isMainBuilding;
        public final Map<String, Integer> normalRooms;  // 部屋タイプ → 未割当数
        public final int ecoRooms;

        public FloorUnassigned(int floorNumber, boolean isMainBuilding,
                               Map<String, Integer> normalRooms, int ecoRooms) {
            this.floorNumber = floorNumber;
            this.isMainBuilding = isMainBuilding;
            this.normalRooms = new HashMap<>(normalRooms);
            this.ecoRooms = ecoRooms;
        }

        public int getTotalNormalRooms() {
            return normalRooms.values().stream().mapToInt(Integer::intValue).sum();
        }

        @Override
        public String toString() {
            String building = isMainBuilding ? "本館" : "別館";
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : normalRooms.entrySet()) {
                if (entry.getValue() > 0) {
                    parts.add(entry.getKey() + "=" + entry.getValue());
                }
            }
            if (ecoRooms > 0) {
                parts.add("ECO=" + ecoRooms);
            }
            return String.format("%s %dF: %s", building, floorNumber, String.join(", ", parts));
        }
    }

    /**
     * 未割当部屋情報クラス
     */
    public static class UnassignedRooms {
        public final List<FloorUnassigned> mainBuilding = new ArrayList<>();
        public final List<FloorUnassigned> annexBuilding = new ArrayList<>();

        public void addMainFloor(int floorNumber, Map<String, Integer> normalRooms, int ecoRooms) {
            int totalNormal = normalRooms.values().stream().mapToInt(Integer::intValue).sum();
            if (totalNormal > 0 || ecoRooms > 0) {
                mainBuilding.add(new FloorUnassigned(floorNumber, true, normalRooms, ecoRooms));
            }
        }

        public void addAnnexFloor(int floorNumber, Map<String, Integer> normalRooms, int ecoRooms) {
            int totalNormal = normalRooms.values().stream().mapToInt(Integer::intValue).sum();
            if (totalNormal > 0 || ecoRooms > 0) {
                annexBuilding.add(new FloorUnassigned(floorNumber, false, normalRooms, ecoRooms));
            }
        }

        public int getMainNormalUnassigned() {
            return mainBuilding.stream().mapToInt(FloorUnassigned::getTotalNormalRooms).sum();
        }

        public int getMainEcoUnassigned() {
            return mainBuilding.stream().mapToInt(f -> f.ecoRooms).sum();
        }

        public int getAnnexNormalUnassigned() {
            return annexBuilding.stream().mapToInt(FloorUnassigned::getTotalNormalRooms).sum();
        }

        public int getAnnexEcoUnassigned() {
            return annexBuilding.stream().mapToInt(f -> f.ecoRooms).sum();
        }

        public int getTotalNormalUnassigned() {
            return getMainNormalUnassigned() + getAnnexNormalUnassigned();
        }

        public int getTotalEcoUnassigned() {
            return getMainEcoUnassigned() + getAnnexEcoUnassigned();
        }

        public int getTotalUnassigned() {
            return getTotalNormalUnassigned() + getTotalEcoUnassigned();
        }

        public boolean hasUnassigned() {
            return getTotalUnassigned() > 0;
        }

        public void printSummary() {
            LOGGER.info("=== 未割当部屋サマリー ===");

            if (!hasUnassigned()) {
                LOGGER.info("未割当部屋はありません。");
                return;
            }

            LOGGER.info(String.format("【本館】通常清掃: %d室, ECO: %d室",
                    getMainNormalUnassigned(), getMainEcoUnassigned()));
            LOGGER.info(String.format("【別館】通常清掃: %d室, ECO: %d室",
                    getAnnexNormalUnassigned(), getAnnexEcoUnassigned()));
            LOGGER.info(String.format("【合計】%d室", getTotalUnassigned()));

            if (!mainBuilding.isEmpty()) {
                LOGGER.info("--- 本館 詳細 ---");
                for (FloorUnassigned floor : mainBuilding) {
                    LOGGER.info("  " + floor);
                }
            }

            if (!annexBuilding.isEmpty()) {
                LOGGER.info("--- 別館 詳細 ---");
                for (FloorUnassigned floor : annexBuilding) {
                    LOGGER.info("  " + floor);
                }
            }
        }
    }

    /**
     * 最適化結果クラス（未割当情報を含む）
     */
    public static class OptimizationResultWithUnassigned {
        public final List<AdaptiveRoomOptimizer.StaffAssignment> assignments;
        public final UnassignedRooms unassignedRooms;
        public final boolean isComplete;

        public OptimizationResultWithUnassigned(
                List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
                UnassignedRooms unassignedRooms) {
            this.assignments = assignments;
            this.unassignedRooms = unassignedRooms;
            this.isComplete = !unassignedRooms.hasUnassigned();
        }
    }

    /**
     * ★追加: 複数解を保持する結果クラス
     */
    public static class MultiSolutionResult {
        public final List<OptimizationResultWithUnassigned> solutions;
        public final int totalSolutionCount;
        public final int currentIndex;

        public MultiSolutionResult(List<OptimizationResultWithUnassigned> solutions) {
            this.solutions = new ArrayList<>(solutions);
            this.totalSolutionCount = solutions.size();
            this.currentIndex = 0;
        }

        public OptimizationResultWithUnassigned getSolution(int index) {
            if (index < 0 || index >= solutions.size()) {
                return solutions.isEmpty() ? null : solutions.get(0);
            }
            return solutions.get(index);
        }
    }

    /**
     * ツイン割り振りパターン
     */
    public static class TwinAssignment {
        public int mainTwinRooms;
        public int annexTwinRooms;

        public TwinAssignment(int main, int annex) {
            this.mainTwinRooms = main;
            this.annexTwinRooms = annex;
        }
    }

    /**
     * 部分解の結果クラス
     */
    public static class PartialSolutionResult {
        public final List<AdaptiveRoomOptimizer.StaffAssignment> assignments;
        public final int totalAssignedRooms;
        public final int totalTargetRooms;
        public final int shortage;
        public final int ecoShortage;
        public final Map<String, Integer> staffShortage;
        // ★不足箇所表示: ECO不足の階→不足室数（不足のある階のみ）
        public final Map<Integer, Integer> ecoShortageByFloor;

        public PartialSolutionResult(List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
                                     int totalAssigned, int totalTarget,
                                     Map<String, Integer> staffShortage,
                                     int ecoShortage,
                                     Map<Integer, Integer> ecoShortageByFloor) {
            this.assignments = assignments;
            this.totalAssignedRooms = totalAssigned;
            this.totalTargetRooms = totalTarget;
            this.shortage = totalTarget - totalAssigned;
            this.staffShortage = staffShortage;
            this.ecoShortage = ecoShortage;
            this.ecoShortageByFloor = ecoShortageByFloor != null ? ecoShortageByFloor : new HashMap<>();
        }
    }

    /**
     * ★不足箇所表示: 部分解の不足内訳（どのスタッフ・どの階か）をログに出力する
     * シングル不足はスタッフ×建物単位のため「スタッフ名＋担当階」、ECO不足は階単位でそのまま表示。
     */
    private static void logShortageDetails(PartialSolutionResult result) {
        for (Map.Entry<String, Integer> entry : result.staffShortage.entrySet()) {
            if (entry.getValue() == null || entry.getValue() <= 0) continue;

            String floorsText = "不明";
            for (AdaptiveRoomOptimizer.StaffAssignment a : result.assignments) {
                if (a.staff.name.equals(entry.getKey())) {
                    List<Integer> floors = new ArrayList<>(a.floors);
                    Collections.sort(floors);
                    StringBuilder sb = new StringBuilder();
                    for (int f : floors) {
                        if (sb.length() > 0) sb.append(",");
                        sb.append(f).append("階");
                    }
                    if (sb.length() > 0) floorsText = sb.toString();
                    break;
                }
            }
            LOGGER.warning(String.format("  └ シングル不足: %s %d室（担当階: %s）",
                    entry.getKey(), entry.getValue(), floorsText));
        }
        for (Map.Entry<Integer, Integer> entry : result.ecoShortageByFloor.entrySet()) {
            if (entry.getValue() > 0) {
                LOGGER.warning(String.format("  └ ECO不足: %d階 %d室", entry.getKey(), entry.getValue()));
            }
        }
    }

    // ================================================================
    // メイン最適化メソッド
    // ================================================================

    /**
     * ★★追加: リネン庫需要の建物別振り分け結果
     * 本館・別館の独立最適化モデルそれぞれに渡す「スタッフ別リネン庫要求階数」を保持する
     */
    public static class LinenDemandSplit {
        public final Map<String, Integer> mainDemand = new HashMap<>();
        public final Map<String, Integer> annexDemand = new HashMap<>();
        public final List<String> errors = new ArrayList<>();
    }

    /**
     * ★★追加: リネン庫担当スタッフの要求階数を本館・別館に振り分ける
     * - 片方の建物のみ担当のスタッフ: その建物に全要求を割り当て
     * - 両建物担当（跨ぎ）のスタッフ: 各建物最大1フロア制約のため、要求2階分なら本館1+別館1、
     *   要求1階分なら空き（売れている階数 - 既割り当て要求）の多い建物側に割り当て
     */
    public static LinenDemandSplit computeLinenDemandSplit(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            int mainFloorCount, int annexFloorCount) {

        LinenDemandSplit split = new LinenDemandSplit();
        if (config == null || config.roomDistribution == null) return split;

        // ★★追加: リネン庫対象階モード（対象階が設定されている場合）
        //   このモードでは要求超過をエラーにせず、CP-SATに渡す「モデル内要求」を実現可能な範囲に
        //   自動調整する。調整で削られた分は後処理（assignLinenClosetFloors のフェーズ2）が
        //   残りの対象階（未販売階など）から割り振るため、要求そのものが失われることはない。
        //   対象階が未設定（null）の場合は従来動作のまま（調整なし・従来どおりのエラー判定）。
        final boolean externalAllowed = AdaptiveRoomOptimizer.getLinenTargetFloors() != null;

        List<AdaptiveRoomOptimizer.ExtendedStaffInfo> crossStaff = new ArrayList<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            if (!info.isLinenClosetCleaning || info.linenClosetFloorCount <= 0) continue;
            String name = info.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist = config.roomDistribution.get(name);
            if (dist == null) {
                if (externalAllowed) {
                    // ★★対象階モード: モデル内要求0（全て後処理で対象階から割り振る）
                    LOGGER.info(String.format(
                            "リネン庫: %s は部屋割り振り設定がないため、全%d階分を後処理で対象階から割り振ります",
                            name, info.linenClosetFloorCount));
                } else {
                    split.errors.add(String.format(
                            "%s: 部屋割り振り設定がないためリネン庫フロアを確保できません", name));
                }
                continue;
            }
            int mainR = dist.mainSingleAssignedRooms + dist.mainTwinAssignedRooms;
            int annexR = dist.annexSingleAssignedRooms + dist.annexTwinAssignedRooms;
            int demand = info.linenClosetFloorCount;

            // ★★追加: 対象階モードでは、モデル内要求を担当可能な最大フロア数までに制限
            //   （緩和ステップまで考慮した上限。validateLinenClosetFeasibility と同じ値）
            if (externalAllowed) {
                AdaptiveRoomOptimizer.PointConstraint pc = config.pointConstraints.get(name);
                boolean isVendor = pc != null && pc.constraintType != null
                        && (pc.constraintType.contains("業者") || pc.constraintType.contains("リライアンス"));
                boolean isBath = info.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE;
                int maxPerBuilding;
                if (isVendor)    maxPerBuilding = 5;
                else if (isBath) maxPerBuilding = 2;
                else             maxPerBuilding = 3;
                if (demand > maxPerBuilding) {
                    LOGGER.info(String.format(
                            "リネン庫: %s の要求%d階分のうち、モデル内は%d階分に制限（残りは後処理で対象階から割り振り）",
                            name, demand, maxPerBuilding));
                    demand = maxPerBuilding;
                }
            }

            if (mainR == 0 && annexR == 0) {
                if (externalAllowed) {
                    // ★★対象階モード: モデル内要求0（全て後処理で対象階から割り振る）
                    LOGGER.info(String.format(
                            "リネン庫: %s は通常室の割り振りがないため、全%d階分を後処理で対象階から割り振ります",
                            name, info.linenClosetFloorCount));
                } else {
                    split.errors.add(String.format(
                            "%s: 通常室の割り振りがないためリネン庫フロア（%d階分）を確保できません",
                            name, demand));
                }
            } else if (mainR > 0 && annexR == 0) {
                split.mainDemand.put(name, demand);
            } else if (annexR > 0 && mainR == 0) {
                split.annexDemand.put(name, demand);
            } else {
                crossStaff.add(info);  // 跨ぎスタッフは片建物スタッフの確定後に振り分け
            }
        }

        // 跨ぎスタッフ: 本館・別館それぞれ最大1フロア担当のため、リネン庫も各館最大1階分
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : crossStaff) {
            String name = info.staff.name;
            int demand = info.linenClosetFloorCount;
            if (demand > 2) {
                if (externalAllowed) {
                    // ★★対象階モード: エラーにせず2階分に制限（残りは後処理で対象階から割り振り）
                    LOGGER.info(String.format(
                            "リネン庫: %s（本館・別館跨ぎ）の要求%d階分のうち、モデル内は2階分に制限（残りは後処理）",
                            name, demand));
                } else {
                    split.errors.add(String.format(
                            "%s: 本館・別館の両方を担当するスタッフは各館1フロアまでのため、リネン庫は最大2階分です（要求: %d階分）",
                            name, demand));
                }
                demand = 2;
            }
            if (demand >= 2) {
                split.mainDemand.put(name, 1);
                split.annexDemand.put(name, 1);
            } else {
                int mainUsed = split.mainDemand.values().stream().mapToInt(Integer::intValue).sum();
                int annexUsed = split.annexDemand.values().stream().mapToInt(Integer::intValue).sum();
                int mainSlack = mainFloorCount - mainUsed;
                int annexSlack = annexFloorCount - annexUsed;
                if (mainSlack >= annexSlack) {
                    split.mainDemand.put(name, 1);
                } else {
                    split.annexDemand.put(name, 1);
                }
            }
        }

        // ★★追加: 対象階モードでは、建物ごとのモデル内要求合計をリネン庫可能な階数
        //   （売れている階∩対象階の数）以内に自動調整する。
        //   削減は要求の大きいスタッフから順に1階分ずつ行う（削減分は後処理へ）。
        if (externalAllowed) {
            reduceDemandToCapacity(split.mainDemand, mainFloorCount, "本館");
            reduceDemandToCapacity(split.annexDemand, annexFloorCount, "別館");
        }

        return split;
    }

    /**
     * ★★追加: 建物内でリネン庫のハード制約に使用できる階数を数える。
     * リネン庫対象階が設定されている場合は「売れている階∩対象階」の数、
     * 未設定（従来動作）の場合は売れている階数そのものを返す。
     */
    private static int countLinenTargetCapacity(List<AdaptiveRoomOptimizer.FloorInfo> floors) {
        if (floors == null) return 0;
        Set<Integer> target = AdaptiveRoomOptimizer.getLinenTargetFloors();
        if (target == null) return floors.size();
        int count = 0;
        for (AdaptiveRoomOptimizer.FloorInfo fi : floors) {
            if (target.contains(fi.floorNumber)) count++;
        }
        return count;
    }

    /**
     * ★★追加: モデル内リネン庫要求の合計が建物のリネン庫可能階数を超える場合、
     * 要求の大きいスタッフ（同数なら名前順）から1階分ずつ削減して収める。
     * 削減された分は後処理（フェーズ2）で対象階から割り振られる。
     */
    private static void reduceDemandToCapacity(Map<String, Integer> demandMap,
                                               int capacity, String buildingName) {
        if (demandMap == null || capacity < 0) return;
        int total = demandMap.values().stream().mapToInt(Integer::intValue).sum();
        while (total > capacity) {
            String target = null;
            int maxDemand = -1;
            List<String> names = new ArrayList<>(demandMap.keySet());
            Collections.sort(names);  // 決定的な順序のため名前順
            for (String name : names) {
                int d = demandMap.get(name);
                if (d > maxDemand) {
                    maxDemand = d;
                    target = name;
                }
            }
            if (target == null || maxDemand <= 0) break;
            int newVal = maxDemand - 1;
            if (newVal <= 0) {
                demandMap.remove(target);
            } else {
                demandMap.put(target, newVal);
            }
            total--;
            LOGGER.info(String.format(
                    "リネン庫: %sのモデル内要求合計が上限(%d階)を超えるため、%s の要求を%d階分に調整（残りは後処理）",
                    buildingName, capacity, target, newVal));
        }
    }

    /**
     * ★★追加: リネン庫設定の事前バリデーション
     * 最適化を実行する前に、リネン庫のハード制約が原理的に成立し得るかをチェックする。
     * 問題がある場合はエラーメッセージのリストを返す（空リスト = 問題なし）。
     */
    public static List<String> validateLinenClosetFeasibility(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            int mainFloorCount, int annexFloorCount) {

        List<String> errors = new ArrayList<>();
        if (config == null || config.roomDistribution == null) return errors;

        // ★★追加: リネン庫対象階モードでは事前エラーチェックを行わない。
        //   売れている階数を超える要求や清掃担当を持たないスタッフの要求は、
        //   computeLinenDemandSplit の自動調整と後処理（フェーズ2）が対象階から
        //   割り振るため、処理を中止すべき致命的エラーにはならない。
        //   （不足が生じた場合は処理完了時に通知メッセージで知らせる）
        if (AdaptiveRoomOptimizer.getLinenTargetFloors() != null) {
            return errors;
        }

        LinenDemandSplit split = computeLinenDemandSplit(config, mainFloorCount, annexFloorCount);
        errors.addAll(split.errors);

        int mainTotal = split.mainDemand.values().stream().mapToInt(Integer::intValue).sum();
        int annexTotal = split.annexDemand.values().stream().mapToInt(Integer::intValue).sum();

        if (mainTotal > mainFloorCount) {
            errors.add(String.format(
                    "本館のリネン庫要求合計（%d階分）が本館の売れている階数（%d階）を超えています",
                    mainTotal, mainFloorCount));
        }
        if (annexTotal > annexFloorCount) {
            errors.add(String.format(
                    "別館のリネン庫要求合計（%d階分）が別館の売れている階数（%d階）を超えています",
                    annexTotal, annexFloorCount));
        }

        // スタッフ個別: 担当しうる最大フロア数を超えるリネン庫要求のチェック
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            if (!info.isLinenClosetCleaning || info.linenClosetFloorCount <= 0) continue;
            String name = info.staff.name;

            AdaptiveRoomOptimizer.PointConstraint pc = config.pointConstraints.get(name);
            boolean isVendor = pc != null && pc.constraintType != null
                    && (pc.constraintType.contains("業者") || pc.constraintType.contains("リライアンス"));
            boolean isBath = info.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE;

            // 緩和ステップまで考慮した1建物あたりの最大フロア数
            int maxPerBuilding;
            if (isVendor)    maxPerBuilding = 5;  // 業者・リライアンス（緩和最終ステップで最大5フロア）
            else if (isBath) maxPerBuilding = 2;  // 大浴清掃（Step2以降で最大2フロア）
            else             maxPerBuilding = 3;  // 通常（「1人だけ3フロア許可」で最大3フロア）

            Integer mainD = split.mainDemand.get(name);
            if (mainD != null && mainD > maxPerBuilding) {
                errors.add(String.format(
                        "%s: リネン庫要求（本館%d階分）が担当可能な最大フロア数（%d）を超えています",
                        name, mainD, maxPerBuilding));
            }
            Integer annexD = split.annexDemand.get(name);
            if (annexD != null && annexD > maxPerBuilding) {
                errors.add(String.format(
                        "%s: リネン庫要求（別館%d階分）が担当可能な最大フロア数（%d）を超えています",
                        name, annexD, maxPerBuilding));
            }
        }

        return errors;
    }

    /**
     * メイン最適化メソッド（未割当情報を含む結果を返す）
     */
    /**
     * ★★★本館ツイン統合: config.roomDistribution 内の本館ツイン数をシングル等へ合算して0にする。
     * 通常は NormalRoomDistributionDialog 側で正規化済みのため何もしないが、
     * 旧データや別経路で本館ツイン数が残っていた場合の防御的正規化。
     * （本館合計・換算は不変。別館ツインには一切触れない）
     */
    private static void normalizeMainTwinInConfig(AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {
        if (config == null || config.roomDistribution == null) return;
        for (NormalRoomDistributionDialog.StaffDistribution dist : config.roomDistribution.values()) {
            if (dist != null && dist.mainTwinAssignedRooms != 0) {
                LOGGER.info(String.format("本館ツイン統合の正規化: %s 本館T=%d をシングル等へ合算",
                        dist.staffName, dist.mainTwinAssignedRooms));
                dist.mainSingleAssignedRooms += dist.mainTwinAssignedRooms;
                dist.mainTwinAssignedRooms = 0;
                dist.updateTotal();
            }
        }
    }

    public static OptimizationResultWithUnassigned optimizeWithUnassigned(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        LOGGER.info("=== CP-SATソルバーによる最適化を開始 ===");
        LOGGER.info("大浴清掃スタッフを含む全スタッフをCP-SATで統合最適化します。");
        LOGGER.info("（大浴清掃スタッフはmaxFloors=1制約により1フロアのみ担当）");

        // ★★★本館ツイン統合: 旧データ互換のための防御的正規化
        normalizeMainTwinInConfig(config);

        // 全スタッフ（大浴清掃スタッフ含む）をCP-SATで最適化
        List<AdaptiveRoomOptimizer.StaffAssignment> assignments =
                optimizeWithCPSAT(buildingData, config, new HashMap<>(), config);

        // 未割当部屋を計算
        UnassignedRooms unassignedRooms = calculateUnassignedRooms(buildingData, assignments);

        if (unassignedRooms.hasUnassigned()) {
            LOGGER.warning("=== 未割当部屋があります ===");
            unassignedRooms.printSummary();
        }

        return new OptimizationResultWithUnassigned(assignments, unassignedRooms);
    }

    /**
     * 従来互換のoptimizeメソッド（List<StaffAssignment>を返す）
     */
    public static List<AdaptiveRoomOptimizer.StaffAssignment> optimize(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        OptimizationResultWithUnassigned result = optimizeWithUnassigned(buildingData, config);
        return result.assignments;
    }

    /**
     * ★追加: 複数解を返す最適化メソッド
     * 最大MAX_SOLUTIONS_TO_KEEP個の異なる解を生成して返す
     */
    public static MultiSolutionResult optimizeMultipleSolutions(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        LOGGER.info("=== CP-SATソルバーによる複数解最適化を開始（最大" + MAX_SOLUTIONS_TO_KEEP + "解）===");
        LOGGER.info("大浴清掃スタッフを含む全スタッフをCP-SATで統合最適化します。");

        // ★★★本館ツイン統合: 旧データ互換のための防御的正規化
        normalizeMainTwinInConfig(config);

        // 全スタッフ（大浴清掃スタッフ含む）をCP-SATで複数解最適化
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> allAssignmentsList =
                optimizeWithCPSATMultiple(buildingData, config, new HashMap<>(), config, MAX_SOLUTIONS_TO_KEEP);

        // 重複を除去して結果を構築
        List<OptimizationResultWithUnassigned> solutions = new ArrayList<>();
        for (List<AdaptiveRoomOptimizer.StaffAssignment> assignments : allAssignmentsList) {
            String pattern = buildFloorPattern(assignments);
            boolean isDuplicate = false;
            for (OptimizationResultWithUnassigned existing : solutions) {
                if (pattern.equals(buildFloorPattern(existing.assignments))) {
                    isDuplicate = true;
                    break;
                }
            }
            if (!isDuplicate) {
                UnassignedRooms unassignedRooms = calculateUnassignedRooms(buildingData, assignments);
                AdaptiveRoomOptimizer.assignLinenClosetFloors(assignments);
                solutions.add(new OptimizationResultWithUnassigned(assignments, unassignedRooms));
                LOGGER.info(String.format("解 %d を採用", solutions.size()));

                if (solutions.size() >= MAX_SOLUTIONS_TO_KEEP) {
                    break;
                }
            }
        }

        if (solutions.isEmpty()) {
            // 解が1つも見つからなかった場合は空の結果を返す
            LOGGER.warning("解が見つかりませんでした。");
            solutions.add(new OptimizationResultWithUnassigned(
                    new ArrayList<>(), calculateUnassignedRooms(buildingData, new ArrayList<>())));
        }

        if (solutions.size() > 0 && solutions.get(0).unassignedRooms.hasUnassigned()) {
            LOGGER.warning("=== 未割当部屋があります ===");
            solutions.get(0).unassignedRooms.printSummary();
        }

        LOGGER.info(String.format("=== 複数解最適化完了: %d個の解を生成 ===", solutions.size()));

        return new MultiSolutionResult(solutions);
    }

    /**
     * CPSAT複数解最適化（本館・別館を独立して解き、クロス積で複数解を生成）
     */
    private static List<List<AdaptiveRoomOptimizer.StaffAssignment>> optimizeWithCPSATMultiple(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            Map<String, AdaptiveRoomOptimizer.StaffAssignment> existingAssignments,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            int maxSolutions) {

        if (config.extendedStaffInfo.isEmpty()) {
            LOGGER.info("CPSAT最適化対象のスタッフがいません。");
            return new ArrayList<>();
        }
        if (buildingData.mainRoomCount == 0 && buildingData.annexRoomCount == 0) {
            LOGGER.info("CPSAT最適化対象の部屋がありません。");
            return new ArrayList<>();
        }

        // === 本館・別館を分離して独立最適化 ===
        AdaptiveRoomOptimizer.BuildingData mainOnlyData = buildingDataMainOnly(buildingData);
        AdaptiveRoomOptimizer.BuildingData annexOnlyData = buildingDataAnnexOnly(buildingData);
        AdaptiveRoomOptimizer.AdaptiveLoadConfig mainConfig = splitConfigForMain(config);
        AdaptiveRoomOptimizer.AdaptiveLoadConfig annexConfig = splitConfigForAnnex(config);

        // ★追加: 跨ぎスタッフのECO担当建物を事前決定
        Set<String> noMainEcoStaff = new HashSet<>();
        Set<String> noAnnexEcoStaff = new HashSet<>();
        determineCrossBuildingEcoSide(config, originalConfig, buildingData, noMainEcoStaff, noAnnexEcoStaff);

        // ★追加: 跨ぎスタッフのチェックアウト専用建物を事前決定
        Set<String> checkoutMainStaff = new HashSet<>();
        Set<String> checkoutAnnexStaff = new HashSet<>();
        determineCrossBuildingCheckoutSide(config, originalConfig, checkoutMainStaff, checkoutAnnexStaff);
        // チェックアウト専用側はECOも禁止、stayover側（反対側）はECO許可に戻す
        noMainEcoStaff.addAll(checkoutMainStaff);
        noAnnexEcoStaff.removeAll(checkoutMainStaff);  // stayover=別館はECO許可
        noAnnexEcoStaff.addAll(checkoutAnnexStaff);
        noMainEcoStaff.removeAll(checkoutAnnexStaff);  // stayover=本館はECO許可

        // ★★追加: リネン庫担当フロアのハード制約用に、要求階数を本館・別館へ振り分け
        // 振り分けにエラーがある場合は制約を適用せず従来動作（後処理マッチングのみ）にフォールバック
        // ★★変更: リネン庫対象階モードでは「売れている階∩対象階」の数を上限として渡す
        //   （対象階が未設定の場合は従来どおり売れている階数そのもの）
        LinenDemandSplit linenSplit = computeLinenDemandSplit(
                config,
                countLinenTargetCapacity(buildingData.mainFloors),
                countLinenTargetCapacity(buildingData.annexFloors));
        Map<String, Integer> mainLinenDemand;
        Map<String, Integer> annexLinenDemand;
        if (linenSplit.errors.isEmpty()) {
            mainLinenDemand = linenSplit.mainDemand;
            annexLinenDemand = linenSplit.annexDemand;
        } else {
            for (String err : linenSplit.errors) {
                LOGGER.severe("リネン庫設定エラー: " + err);
            }
            LOGGER.severe("リネン庫ハード制約を適用せずに最適化を続行します（リネン庫が不足する可能性があります）");
            mainLinenDemand = null;
            annexLinenDemand = null;
        }

        List<List<AdaptiveRoomOptimizer.StaffAssignment>> mainSolutions = new ArrayList<>();
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> annexSolutions = new ArrayList<>();

        // 本館複数解最適化（2人→3人→緩和ステップ）
        if (!mainConfig.extendedStaffInfo.isEmpty() && mainOnlyData.mainRoomCount > 0) {
            LOGGER.info("=== 本館独立CPSAT複数解最適化を開始 ===");
            // Step1: 1フロア2人→3人で試行（業者上限3フロア）
            for (int maxStaffPerFloor = INITIAL_MAX_STAFF_PER_FLOOR;
                 maxStaffPerFloor <= MAX_STAFF_PER_FLOOR_LIMIT; maxStaffPerFloor++) {
                List<List<AdaptiveRoomOptimizer.StaffAssignment>> results =
                        optimizeWithRelaxationMultiple(mainOnlyData, mainConfig,
                                existingAssignments, RelaxationConfig.STEP1, originalConfig, maxSolutions, maxStaffPerFloor, noMainEcoStaff, checkoutMainStaff, checkoutAnnexStaff, mainLinenDemand);
                if (results != null && !results.isEmpty()) {
                    LOGGER.info(String.format("本館: 1フロア最大%d人制限で%d個の解が見つかりました。", maxStaffPerFloor, results.size()));
                    mainSolutions = results;
                    break;
                }
                LOGGER.warning(String.format("本館: 1フロア%d人制限では完全解なし。", maxStaffPerFloor));
            }
            // Step1_5以降の緩和（Step1で解なしの場合）
            if (mainSolutions.isEmpty()) {
                RelaxationConfig[] relaxSteps = {
                        RelaxationConfig.STEP1_5,
                        RelaxationConfig.STEP1_7_MAIN,  // ★Step1_7: 大浴2フロア目ECO専用
                        RelaxationConfig.STEP2_MAIN,
                        RelaxationConfig.STEP3_MAIN,
                        RelaxationConfig.STEP4_MAIN   // ★追加
                };
                for (RelaxationConfig step : relaxSteps) {
                    List<List<AdaptiveRoomOptimizer.StaffAssignment>> results =
                            optimizeWithRelaxationMultiple(mainOnlyData, mainConfig,
                                    existingAssignments, step, originalConfig, maxSolutions, MAX_STAFF_PER_FLOOR_LIMIT, noMainEcoStaff, checkoutMainStaff, checkoutAnnexStaff, mainLinenDemand);
                    if (results != null && !results.isEmpty()) {
                        LOGGER.info(String.format("本館: %s で%d個の解が見つかりました。", step, results.size()));
                        mainSolutions = results;
                        break;
                    }
                    LOGGER.warning("本館: " + step + " では完全解なし。次のステップへ。");
                }
            }
            if (mainSolutions.isEmpty()) {
                LOGGER.warning("本館: 解が見つかりませんでした。");
                mainSolutions.add(new ArrayList<>());
            }
        } else {
            LOGGER.info("本館: 対象スタッフまたは部屋なし、スキップ");
            mainSolutions.add(new ArrayList<>());
        }

        // 別館複数解最適化（2人→3人→緩和ステップ）
        if (!annexConfig.extendedStaffInfo.isEmpty() && annexOnlyData.annexRoomCount > 0) {
            LOGGER.info("=== 別館独立CPSAT複数解最適化を開始 ===");
            // Step1: 1フロア2人→3人で試行（業者上限3フロア）
            for (int maxStaffPerFloor = INITIAL_MAX_STAFF_PER_FLOOR;
                 maxStaffPerFloor <= MAX_STAFF_PER_FLOOR_LIMIT; maxStaffPerFloor++) {
                List<List<AdaptiveRoomOptimizer.StaffAssignment>> results =
                        optimizeWithRelaxationMultiple(annexOnlyData, annexConfig,
                                existingAssignments, RelaxationConfig.STEP1, originalConfig, maxSolutions, maxStaffPerFloor, noAnnexEcoStaff, checkoutMainStaff, checkoutAnnexStaff, annexLinenDemand);
                if (results != null && !results.isEmpty()) {
                    LOGGER.info(String.format("別館: 1フロア最大%d人制限で%d個の解が見つかりました。", maxStaffPerFloor, results.size()));
                    annexSolutions = results;
                    break;
                }
                LOGGER.warning(String.format("別館: 1フロア%d人制限では完全解なし。", maxStaffPerFloor));
            }
            // Step1_5・Step2_ANNEXの緩和（Step1で解なしの場合）
            if (annexSolutions.isEmpty()) {
                RelaxationConfig[] relaxSteps = {
                        RelaxationConfig.STEP1_5,
                        RelaxationConfig.STEP2_ANNEX,
                        RelaxationConfig.STEP3_ANNEX   // ★追加
                };
                for (RelaxationConfig step : relaxSteps) {
                    List<List<AdaptiveRoomOptimizer.StaffAssignment>> results =
                            optimizeWithRelaxationMultiple(annexOnlyData, annexConfig,
                                    existingAssignments, step, originalConfig, maxSolutions, MAX_STAFF_PER_FLOOR_LIMIT, noAnnexEcoStaff, checkoutMainStaff, checkoutAnnexStaff, annexLinenDemand);
                    if (results != null && !results.isEmpty()) {
                        LOGGER.info(String.format("別館: %s で%d個の解が見つかりました。", step, results.size()));
                        annexSolutions = results;
                        break;
                    }
                    LOGGER.warning("別館: " + step + " では完全解なし。次のステップへ。");
                }
            }
            if (annexSolutions.isEmpty()) {
                LOGGER.warning("別館: 解が見つかりませんでした。");
                annexSolutions.add(new ArrayList<>());
            }
        } else {
            LOGGER.info("別館: 対象スタッフまたは部屋なし、スキップ");
            annexSolutions.add(new ArrayList<>());
        }

        // === 本館解×別館解の全組み合わせを生成し、スコアで上位maxSolutions件を選出 ===
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> allCombinations = new ArrayList<>();
        for (List<AdaptiveRoomOptimizer.StaffAssignment> mainSol : mainSolutions) {
            for (List<AdaptiveRoomOptimizer.StaffAssignment> annexSol : annexSolutions) {
                List<AdaptiveRoomOptimizer.StaffAssignment> merged =
                        mergeMainAnnexAssignments(mainSol, annexSol, config);
                allCombinations.add(merged);
            }
        }
        LOGGER.info(String.format("本館%d解×別館%d解 = 全%d通りの組み合わせを生成、スコアリング開始",
                mainSolutions.size(), annexSolutions.size(), allCombinations.size()));

        // 各組み合わせの換算スコアばらつきを計算してソート
        allCombinations.sort((a, b) -> {
            double scoreA = calculateCombinationSpread(a, config);
            double scoreB = calculateCombinationSpread(b, config);
            return Double.compare(scoreA, scoreB);
        });

        // ★★ツイン回避: 「リネン庫付き大浴スタッフがツイン清掃あり本館フロアを担当しない」解を
        // 先頭（解1）へ移動する。解2以降は従来どおり換算ばらつき昇順のままのため、
        // 解2は「ポイント差が最小の解」（従来の解1相当）になる。
        // 完全回避の解がない場合は違反数が最小の解を先頭にする。
        Set<Integer> mainTwinFloors = collectMainTwinFloors(buildingData);
        if (!mainTwinFloors.isEmpty() && allCombinations.size() > 1) {
            int bestIdx = 0;
            int bestViolations = Integer.MAX_VALUE;
            for (int i = 0; i < allCombinations.size(); i++) {
                int v = countLinenBathTwinFloorViolations(allCombinations.get(i), mainTwinFloors);
                if (v < bestViolations) {
                    bestViolations = v;
                    bestIdx = i;
                }
                if (bestViolations == 0) break;  // ばらつき昇順で最初に見つかる完全回避解が最良
            }
            if (bestIdx > 0) {
                allCombinations.add(0, allCombinations.remove(bestIdx));
            }
            LOGGER.info(String.format(
                    "ツイン回避ソート: 解1のツインあり階担当数=%d（0=完全回避）", bestViolations));
        }

        // 上位maxSolutions件を返す
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> combined =
                allCombinations.subList(0, Math.min(maxSolutions, allCombinations.size()));
        LOGGER.info(String.format("スコアリング完了: 上位%d件を選出", combined.size()));
        return new ArrayList<>(combined);
    }
    // ================================================================
    // 未割当計算メソッド
    // ================================================================

    /**
     * 未割当部屋を計算
     */
    private static UnassignedRooms calculateUnassignedRooms(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments) {

        UnassignedRooms unassigned = new UnassignedRooms();

        // 割り振り済みの部屋数を集計
        Map<Integer, Map<String, Integer>> assignedMainNormal = new HashMap<>();
        Map<Integer, Integer> assignedMainEco = new HashMap<>();
        Map<Integer, Map<String, Integer>> assignedAnnexNormal = new HashMap<>();
        Map<Integer, Integer> assignedAnnexEco = new HashMap<>();

        for (AdaptiveRoomOptimizer.StaffAssignment sa : assignments) {
            // 本館
            for (Map.Entry<Integer, AdaptiveRoomOptimizer.RoomAllocation> entry
                    : sa.mainBuildingAssignments.entrySet()) {
                int floor = entry.getKey();
                AdaptiveRoomOptimizer.RoomAllocation alloc = entry.getValue();

                assignedMainNormal.computeIfAbsent(floor, k -> new HashMap<>());
                for (Map.Entry<String, Integer> roomEntry : alloc.roomCounts.entrySet()) {
                    assignedMainNormal.get(floor).merge(
                            roomEntry.getKey(), roomEntry.getValue(), Integer::sum);
                }
                assignedMainEco.merge(floor, alloc.ecoRooms, Integer::sum);
            }

            // 別館
            for (Map.Entry<Integer, AdaptiveRoomOptimizer.RoomAllocation> entry
                    : sa.annexBuildingAssignments.entrySet()) {
                int floor = entry.getKey();
                AdaptiveRoomOptimizer.RoomAllocation alloc = entry.getValue();

                assignedAnnexNormal.computeIfAbsent(floor, k -> new HashMap<>());
                for (Map.Entry<String, Integer> roomEntry : alloc.roomCounts.entrySet()) {
                    assignedAnnexNormal.get(floor).merge(
                            roomEntry.getKey(), roomEntry.getValue(), Integer::sum);
                }
                assignedAnnexEco.merge(floor, alloc.ecoRooms, Integer::sum);
            }
        }

        // 本館の未割当を計算
        for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
            Map<String, Integer> unassignedNormal = new HashMap<>();
            Map<String, Integer> assigned = assignedMainNormal.getOrDefault(
                    floor.floorNumber, new HashMap<>());

            for (Map.Entry<String, Integer> entry : floor.roomCounts.entrySet()) {
                String roomType = entry.getKey();
                int total = entry.getValue();
                int used = assigned.getOrDefault(roomType, 0);
                int remaining = total - used;
                if (remaining > 0) {
                    unassignedNormal.put(roomType, remaining);
                }
            }

            int assignedEco = assignedMainEco.getOrDefault(floor.floorNumber, 0);
            int unassignedEco = Math.max(0, floor.ecoRooms - assignedEco);

            unassigned.addMainFloor(floor.floorNumber, unassignedNormal, unassignedEco);
        }

        // 別館の未割当を計算
        for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
            Map<String, Integer> unassignedNormal = new HashMap<>();
            Map<String, Integer> assigned = assignedAnnexNormal.getOrDefault(
                    floor.floorNumber, new HashMap<>());

            for (Map.Entry<String, Integer> entry : floor.roomCounts.entrySet()) {
                String roomType = entry.getKey();
                int total = entry.getValue();
                int used = assigned.getOrDefault(roomType, 0);
                int remaining = total - used;
                if (remaining > 0) {
                    unassignedNormal.put(roomType, remaining);
                }
            }

            int assignedEco = assignedAnnexEco.getOrDefault(floor.floorNumber, 0);
            int unassignedEco = Math.max(0, floor.ecoRooms - assignedEco);

            unassigned.addAnnexFloor(floor.floorNumber, unassignedNormal, unassignedEco);
        }

        return unassigned;
    }

    /**
     * CPSAT最適化（本館・別館を独立して解く）
     */
    private static List<AdaptiveRoomOptimizer.StaffAssignment> optimizeWithCPSAT(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            Map<String, AdaptiveRoomOptimizer.StaffAssignment> existingAssignments,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig) {

        if (config.extendedStaffInfo.isEmpty()) {
            LOGGER.info("CPSAT最適化対象のスタッフがいません。");
            return new ArrayList<>();
        }
        if (buildingData.mainRoomCount == 0 && buildingData.annexRoomCount == 0) {
            LOGGER.info("CPSAT最適化対象の部屋がありません。");
            return new ArrayList<>();
        }

        // === 本館・別館を分離して独立最適化 ===
        AdaptiveRoomOptimizer.BuildingData mainOnlyData = buildingDataMainOnly(buildingData);
        AdaptiveRoomOptimizer.BuildingData annexOnlyData = buildingDataAnnexOnly(buildingData);
        AdaptiveRoomOptimizer.AdaptiveLoadConfig mainConfig = splitConfigForMain(config);
        AdaptiveRoomOptimizer.AdaptiveLoadConfig annexConfig = splitConfigForAnnex(config);

        // ★追加: 跨ぎスタッフのECO担当建物を事前決定
        // ECO室数が多い建物をECO担当側とし、少ない建物はECO割り振り禁止
        Set<String> noMainEcoStaff = new HashSet<>();   // 本館でECO禁止（別館がECO担当）
        Set<String> noAnnexEcoStaff = new HashSet<>();  // 別館でECO禁止（本館がECO担当）
        determineCrossBuildingEcoSide(config, originalConfig, buildingData, noMainEcoStaff, noAnnexEcoStaff);

        // ★追加: 跨ぎスタッフのチェックアウト専用建物を事前決定
        Set<String> checkoutMainStaff = new HashSet<>();  // 本館がcheckout専用
        Set<String> checkoutAnnexStaff = new HashSet<>(); // 別館がcheckout専用
        determineCrossBuildingCheckoutSide(config, originalConfig, checkoutMainStaff, checkoutAnnexStaff);
        // チェックアウト専用側はECOも禁止、stayover側（反対側）はECO許可に戻す
        noMainEcoStaff.addAll(checkoutMainStaff);
        noAnnexEcoStaff.removeAll(checkoutMainStaff);  // stayover=別館はECO許可
        noAnnexEcoStaff.addAll(checkoutAnnexStaff);
        noMainEcoStaff.removeAll(checkoutAnnexStaff);  // stayover=本館はECO許可

        // ★★追加: リネン庫担当フロアのハード制約用に、要求階数を本館・別館へ振り分け
        // 振り分けにエラーがある場合は制約を適用せず従来動作（後処理マッチングのみ）にフォールバック
        // ★★変更: リネン庫対象階モードでは「売れている階∩対象階」の数を上限として渡す
        //   （対象階が未設定の場合は従来どおり売れている階数そのもの）
        LinenDemandSplit linenSplit = computeLinenDemandSplit(
                config,
                countLinenTargetCapacity(buildingData.mainFloors),
                countLinenTargetCapacity(buildingData.annexFloors));
        Map<String, Integer> mainLinenDemand;
        Map<String, Integer> annexLinenDemand;
        if (linenSplit.errors.isEmpty()) {
            mainLinenDemand = linenSplit.mainDemand;
            annexLinenDemand = linenSplit.annexDemand;
        } else {
            for (String err : linenSplit.errors) {
                LOGGER.severe("リネン庫設定エラー: " + err);
            }
            LOGGER.severe("リネン庫ハード制約を適用せずに最適化を続行します（リネン庫が不足する可能性があります）");
            mainLinenDemand = null;
            annexLinenDemand = null;
        }

        List<AdaptiveRoomOptimizer.StaffAssignment> mainResult = new ArrayList<>();
        List<AdaptiveRoomOptimizer.StaffAssignment> annexResult = new ArrayList<>();

        // 本館最適化（2人→3人→緩和ステップ）
        if (!mainConfig.extendedStaffInfo.isEmpty() && mainOnlyData.mainRoomCount > 0) {
            LOGGER.info("=== 本館独立CPSAT最適化を開始 ===");
            // Step1: 1フロア2人→3人で試行（業者上限3フロア）
            for (int maxStaffPerFloor = INITIAL_MAX_STAFF_PER_FLOOR;
                 maxStaffPerFloor <= MAX_STAFF_PER_FLOOR_LIMIT; maxStaffPerFloor++) {
                List<AdaptiveRoomOptimizer.StaffAssignment> result =
                        optimizeWithRelaxation(mainOnlyData, mainConfig,
                                existingAssignments, RelaxationConfig.STEP1, originalConfig, maxStaffPerFloor, noMainEcoStaff, checkoutMainStaff, checkoutAnnexStaff, mainLinenDemand);
                if (result != null && !result.isEmpty()) {
                    LOGGER.info(String.format("本館: 1フロア最大%d人制限で完全解が見つかりました。", maxStaffPerFloor));
                    mainResult = result;
                    break;
                }
                LOGGER.warning(String.format("本館: 1フロア%d人制限では完全解なし。", maxStaffPerFloor));
            }
            // Step1_5以降の緩和（Step1で解なしの場合）
            if (mainResult.isEmpty()) {
                RelaxationConfig[] relaxSteps = {
                        RelaxationConfig.STEP1_5,
                        RelaxationConfig.STEP1_7_MAIN,  // ★Step1_7: 大浴2フロア目ECO専用
                        RelaxationConfig.STEP2_MAIN,
                        RelaxationConfig.STEP3_MAIN,
                        RelaxationConfig.STEP4_MAIN   // ★追加
                };
                for (RelaxationConfig step : relaxSteps) {
                    List<AdaptiveRoomOptimizer.StaffAssignment> result =
                            optimizeWithRelaxation(mainOnlyData, mainConfig,
                                    existingAssignments, step, originalConfig, MAX_STAFF_PER_FLOOR_LIMIT, noMainEcoStaff, checkoutMainStaff, checkoutAnnexStaff, mainLinenDemand);
                    if (result != null && !result.isEmpty()) {
                        LOGGER.info("本館: " + step + " で完全解が見つかりました。");
                        mainResult = result;
                        break;
                    }
                    LOGGER.warning("本館: " + step + " では完全解なし。次のステップへ。");
                }
            }
            if (mainResult.isEmpty()) {
                LOGGER.warning("本館: 全ステップで完全解が見つかりませんでした。未割当が発生します。");
            }
        } else {
            LOGGER.info("本館: 対象スタッフまたは部屋なし、スキップ");
        }

        // 別館最適化（2人→3人→緩和ステップ）
        if (!annexConfig.extendedStaffInfo.isEmpty() && annexOnlyData.annexRoomCount > 0) {
            LOGGER.info("=== 別館独立CPSAT最適化を開始 ===");
            // Step1: 1フロア2人→3人で試行（業者上限3フロア）
            for (int maxStaffPerFloor = INITIAL_MAX_STAFF_PER_FLOOR;
                 maxStaffPerFloor <= MAX_STAFF_PER_FLOOR_LIMIT; maxStaffPerFloor++) {
                List<AdaptiveRoomOptimizer.StaffAssignment> result =
                        optimizeWithRelaxation(annexOnlyData, annexConfig,
                                existingAssignments, RelaxationConfig.STEP1, originalConfig, maxStaffPerFloor, noAnnexEcoStaff, checkoutMainStaff, checkoutAnnexStaff, annexLinenDemand);
                if (result != null && !result.isEmpty()) {
                    LOGGER.info(String.format("別館: 1フロア最大%d人制限で完全解が見つかりました。", maxStaffPerFloor));
                    annexResult = result;
                    break;
                }
                LOGGER.warning(String.format("別館: 1フロア%d人制限では完全解なし。", maxStaffPerFloor));
            }
            // Step1_5・Step2_ANNEXの緩和（Step1で解なしの場合）
            if (annexResult.isEmpty()) {
                RelaxationConfig[] relaxSteps = {
                        RelaxationConfig.STEP1_5,
                        RelaxationConfig.STEP2_ANNEX,
                        RelaxationConfig.STEP3_ANNEX   // ★追加
                };
                for (RelaxationConfig step : relaxSteps) {
                    List<AdaptiveRoomOptimizer.StaffAssignment> result =
                            optimizeWithRelaxation(annexOnlyData, annexConfig,
                                    existingAssignments, step, originalConfig, MAX_STAFF_PER_FLOOR_LIMIT, noAnnexEcoStaff, checkoutMainStaff, checkoutAnnexStaff, annexLinenDemand);
                    if (result != null && !result.isEmpty()) {
                        LOGGER.info("別館: " + step + " で完全解が見つかりました。");
                        annexResult = result;
                        break;
                    }
                    LOGGER.warning("別館: " + step + " では完全解なし。次のステップへ。");
                }
            }
            if (annexResult.isEmpty()) {
                LOGGER.warning("別館: 全ステップで完全解が見つかりませんでした。未割当が発生します。");
            }
        } else {
            LOGGER.info("別館: 対象スタッフまたは部屋なし、スキップ");
        }

        return mergeMainAnnexAssignments(mainResult, annexResult, config);
    }

    /**
     * 緩和設定付きCPSAT最適化（単一解）
     * 完全解が見つかった場合のみ返す。見つからない場合はnullを返し呼び出し側が次のステップへ進む。
     * 全ステップで完全解なしの場合は最終ステップで部分解を使用する。
     */
    private static List<AdaptiveRoomOptimizer.StaffAssignment> optimizeWithRelaxation(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            Map<String, AdaptiveRoomOptimizer.StaffAssignment> existingAssignments,
            RelaxationConfig relaxConfig,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            int maxStaffPerFloor,
            Set<String> noEcoStaff,
            Set<String> checkoutMainStaff,
            Set<String> checkoutAnnexStaff,
            Map<String, Integer> linenFloorDemand) {

        LOGGER.info(String.format("=== CPSAT最適化（%s, 1フロア最大%d人）===", relaxConfig, maxStaffPerFloor));

        List<Map<String, TwinAssignment>> twinPatterns = generateTwinPatterns(buildingData, config);
        if (twinPatterns.isEmpty()) {
            LOGGER.warning("ツインパターンが生成されませんでした。空の結果を返します。");
            return new ArrayList<>();
        }

        Map<String, TwinAssignment> twinPattern = twinPatterns.get(0);
        List<PartialSolutionResult> results =
                assignRoomsMultiple(buildingData, config, twinPattern, maxStaffPerFloor, relaxConfig, 1, originalConfig, noEcoStaff, checkoutMainStaff, checkoutAnnexStaff, linenFloorDemand);

        for (PartialSolutionResult result : results) {
            if (result.shortage == 0) {
                LOGGER.info("完全解が見つかりました。");
                return result.assignments;
            }
        }

        // 最終手段ステップ（allowOneStaffThreeFloors=true）でも解なしの場合は部分解を返す
        if (relaxConfig.allowOneStaffThreeFloors && !results.isEmpty()) {
            results.sort((a, b) -> Integer.compare(a.shortage, b.shortage));
            PartialSolutionResult best = results.get(0);
            LOGGER.warning("=== 完全な解が見つかりませんでした（最終手段まで試行済み）===");
            LOGGER.warning(String.format("最良の部分解を使用: 割り振り済み=%d室 / 目標=%d室（未割当=%d室）",
                    best.totalAssignedRooms, best.totalTargetRooms, best.shortage));
            logShortageDetails(best);  // ★不足箇所表示: どのスタッフ・どの階で不足しているか
            return best.assignments;
        }

        // 完全解なし → 次のステップへ
        return null;
    }

    /**
     * 緩和設定付きCPSAT最適化（複数解）
     * 完全解が見つかった場合のみリストを返す。見つからない場合はnullを返し呼び出し側が次のステップへ進む。
     * 最終手段ステップでも完全解なしの場合は部分解リストを返す。
     */
    private static List<List<AdaptiveRoomOptimizer.StaffAssignment>> optimizeWithRelaxationMultiple(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            Map<String, AdaptiveRoomOptimizer.StaffAssignment> existingAssignments,
            RelaxationConfig relaxConfig,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            int maxSolutions,
            int maxStaffPerFloor,
            Set<String> noEcoStaff,
            Set<String> checkoutMainStaff,
            Set<String> checkoutAnnexStaff,
            Map<String, Integer> linenFloorDemand) {

        LOGGER.info(String.format("=== CPSAT複数解最適化（%s, 1フロア最大%d人, 最大%d解）===",
                relaxConfig, maxStaffPerFloor, maxSolutions));

        // === 各建物・各階の部屋数をログ出力 ===
        LOGGER.info("=== 建物フロア別 部屋数一覧 ===");
        for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("  本館 %dF: ", floor.floorNumber));
            for (Map.Entry<String, Integer> e : floor.roomCounts.entrySet()) {
                if (e.getValue() > 0) {
                    sb.append(String.format("%s=%d ", e.getKey(), e.getValue()));
                }
            }
            sb.append(String.format("(ECO=%d, 合計=%d)", floor.ecoRooms, floor.getTotalNormalRooms()));
            LOGGER.info(sb.toString());
        }
        for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("  別館 %dF: ", floor.floorNumber));
            for (Map.Entry<String, Integer> e : floor.roomCounts.entrySet()) {
                if (e.getValue() > 0) {
                    sb.append(String.format("%s=%d ", e.getKey(), e.getValue()));
                }
            }
            sb.append(String.format("(ECO=%d, 合計=%d)", floor.ecoRooms, floor.getTotalNormalRooms()));
            LOGGER.info(sb.toString());
        }

        List<Map<String, TwinAssignment>> twinPatterns = generateTwinPatterns(buildingData, config);

        if (twinPatterns.isEmpty()) {
            LOGGER.warning("ツインパターンが生成されませんでした。空の結果を返します。");
            return new ArrayList<>();
        }

        Map<String, TwinAssignment> twinPattern = twinPatterns.get(0);

        List<PartialSolutionResult> allResults =
                assignRoomsMultiple(buildingData, config, twinPattern, maxStaffPerFloor, relaxConfig, maxSolutions, originalConfig, noEcoStaff, checkoutMainStaff, checkoutAnnexStaff, linenFloorDemand);

        // 完全解・ECO部分解・部分解を分離
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> completeSolutions = new ArrayList<>();
        List<PartialSolutionResult> ecoPartialResults = new ArrayList<>();
        List<PartialSolutionResult> partialResults    = new ArrayList<>();

        for (PartialSolutionResult result : allResults) {
            if (result.shortage == 0 && result.ecoShortage == 0) {
                if (completeSolutions.size() < maxSolutions &&
                        !isDuplicateSolution(completeSolutions, result.assignments)) {
                    completeSolutions.add(result.assignments);
                    LOGGER.info(String.format("完全解 %d を発見", completeSolutions.size()));
                }
            } else if (result.shortage == 0) {
                ecoPartialResults.add(result);
            } else {
                partialResults.add(result);
            }
        }

        // 完全解が見つかった場合はそれを返す
        if (!completeSolutions.isEmpty()) {
            LOGGER.info(String.format("合計 %d 個の完全解を発見", completeSolutions.size()));
            return completeSolutions;
        }

        // 最終手段ステップ以外は null を返して次のステップへ
        if (!relaxConfig.allowOneStaffThreeFloors) {
            return null;
        }

        // 最終手段ステップでも完全解なし → ECO部分解、次いで部分解を返す
        if (!ecoPartialResults.isEmpty()) {
            LOGGER.warning("=== ECO完全解が見つかりませんでした。ECO部分解（シングルOK）を使用します ===");
            ecoPartialResults.sort((a, b) -> Integer.compare(a.ecoShortage, b.ecoShortage));
            List<List<AdaptiveRoomOptimizer.StaffAssignment>> results = new ArrayList<>();
            for (int i = 0; i < Math.min(maxSolutions, ecoPartialResults.size()); i++) {
                LOGGER.warning(String.format("  ECO部分解 %d: ECO shortage=%d", i + 1, ecoPartialResults.get(i).ecoShortage));
                logShortageDetails(ecoPartialResults.get(i));  // ★不足箇所表示: どの階でECO不足か
                results.add(ecoPartialResults.get(i).assignments);
            }
            return results;
        }

        if (!partialResults.isEmpty()) {
            LOGGER.warning("=== 完全な解が見つかりませんでした。部分解を使用します ===");
            partialResults.sort((a, b) -> Integer.compare(a.shortage, b.shortage));
            List<List<AdaptiveRoomOptimizer.StaffAssignment>> results = new ArrayList<>();
            for (int i = 0; i < Math.min(maxSolutions, partialResults.size()); i++) {
                // ★不足箇所表示: 採用する部分解ごとに、どのスタッフ・どの階で不足しているかを表示
                LOGGER.warning(String.format("  部分解 %d: シングルshortage=%d, ECO shortage=%d",
                        i + 1, partialResults.get(i).shortage, partialResults.get(i).ecoShortage));
                logShortageDetails(partialResults.get(i));
                results.add(partialResults.get(i).assignments);
            }
            return results;
        }

        return null;
    }

    /**
     *  解の重複チェック（簡易版：スタッフごとの担当フロアの組み合わせで判定）
     */
    private static boolean isDuplicateSolution(
            List<List<AdaptiveRoomOptimizer.StaffAssignment>> existingSolutions,
            List<AdaptiveRoomOptimizer.StaffAssignment> newSolution) {

        if (existingSolutions.isEmpty()) {
            return false;
        }

        // 新しい解のフロア割り当てパターンを文字列化
        String newPattern = buildFloorPattern(newSolution);

        for (List<AdaptiveRoomOptimizer.StaffAssignment> existing : existingSolutions) {
            String existingPattern = buildFloorPattern(existing);
            if (newPattern.equals(existingPattern)) {
                return true;
            }
        }
        return false;
    }

    /**
     *  解のフロア割り当てパターンを文字列化
     */
    private static String buildFloorPattern(List<AdaptiveRoomOptimizer.StaffAssignment> assignments) {
        StringBuilder sb = new StringBuilder();

        // スタッフ名でソートして一貫性を保つ
        List<AdaptiveRoomOptimizer.StaffAssignment> sorted = new ArrayList<>(assignments);
        sorted.sort((a, b) -> a.staff.name.compareTo(b.staff.name));

        for (AdaptiveRoomOptimizer.StaffAssignment sa : sorted) {
            sb.append(sa.staff.name).append(":");
            List<Integer> floors = new ArrayList<>(sa.floors);
            Collections.sort(floors);
            for (Integer f : floors) {
                sb.append(f).append(",");
            }
            sb.append(";");
        }
        return sb.toString();
    }

    /**
     * ツインパターン生成
     */
    private static List<Map<String, TwinAssignment>> generateTwinPatterns(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        List<Map<String, TwinAssignment>> patterns = new ArrayList<>();
        Map<String, TwinAssignment> basePattern = new HashMap<>();

        LOGGER.info("=== config.roomDistribution の内容 ===");
        for (Map.Entry<String, NormalRoomDistributionDialog.StaffDistribution> entry : config.roomDistribution.entrySet()) {
            NormalRoomDistributionDialog.StaffDistribution dist = entry.getValue();
            // ★追加: シングルも出力
            LOGGER.info(String.format("  %s: 本館S=%d, 本館T=%d, 別館S=%d, 別館T=%d",
                    entry.getKey(),
                    dist.mainSingleAssignedRooms, dist.mainTwinAssignedRooms,
                    dist.annexSingleAssignedRooms, dist.annexTwinAssignedRooms));
        }

        LOGGER.info("=== config.roomDistribution の内容 ===");

        int totalMainTwin = 0, totalAnnexTwin = 0;

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : config.extendedStaffInfo) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;

            if (dist != null && (dist.mainTwinAssignedRooms > 0 || dist.annexTwinAssignedRooms > 0)) {
                basePattern.put(staffName, new TwinAssignment(
                        dist.mainTwinAssignedRooms, dist.annexTwinAssignedRooms));
                LOGGER.info("  " + staffName + ": 本館ツイン=" + dist.mainTwinAssignedRooms +
                        ", 別館ツイン=" + dist.annexTwinAssignedRooms);
                totalMainTwin += dist.mainTwinAssignedRooms;
                totalAnnexTwin += dist.annexTwinAssignedRooms;
            } else {
                basePattern.put(staffName, new TwinAssignment(0, 0));
            }
        }

        LOGGER.info("合計: 本館ツイン=" + totalMainTwin + ", 別館ツイン=" + totalAnnexTwin);
        patterns.add(basePattern);
        // ユーザー設定のツイン数配分をそのまま使用（スタッフ間の移動パターンは廃止）
        // ツインのフロア配置はCP-SATソルバーが最適化する

        return patterns;
    }

    /**
     * ツインとシングルを一括でCP-SATソルバーに解かせる。
     * ツインのフロア配置もソルバーが最適化する。
     * ユーザー設定のツイン数は変更しない（ハード制約）。
     *
     * ★複数解対応: 解が見つかるたびにそのフロア割り当てパターンを禁止（nogood）して再ソルブ。
     */
    private static List<PartialSolutionResult> assignRoomsMultiple(
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            Map<String, TwinAssignment> twinPattern,
            int maxStaffPerFloor,
            RelaxationConfig relaxConfig,
            int maxSolutions,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            Set<String> noEcoStaff,
            Set<String> checkoutMainStaff,
            Set<String> checkoutAnnexStaff,
            Map<String, Integer> linenFloorDemand) {

        CpModel model = new CpModel();

        List<AdaptiveRoomOptimizer.ExtendedStaffInfo> staffList = config.extendedStaffInfo;
        List<AdaptiveRoomOptimizer.FloorInfo> allFloors = new ArrayList<>();
        allFloors.addAll(buildingData.mainFloors);
        allFloors.addAll(buildingData.annexFloors);

        Map<String, IntVar> xVars = new HashMap<>();    // シングル変数
        Map<String, IntVar> twinVars = new HashMap<>();  // ツイン変数
        Map<String, IntVar> ecoVars = new HashMap<>();   // ECO変数
        Map<String, BoolVar> yVars = new HashMap<>();    // フロア使用変数

        // === 変数作成 ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;
            if (dist == null) continue;

            TwinAssignment ta = twinPattern.get(staffName);
            boolean hasMainSingles = dist.mainSingleAssignedRooms > 0;
            boolean hasAnnexSingles = dist.annexSingleAssignedRooms > 0;
            boolean hasMainTwins = (ta != null && ta.mainTwinRooms > 0);
            boolean hasAnnexTwins = (ta != null && ta.annexTwinRooms > 0);
            boolean hasMainWork = hasMainSingles || hasMainTwins || dist.mainEcoAssignedRooms > 0;
            boolean hasAnnexWork = hasAnnexSingles || hasAnnexTwins || dist.annexEcoAssignedRooms > 0;

            // ★追加: 跨ぎスタッフのECO禁止フラグ（noEcoStaffに含まれる場合はECO変数を作成しない）
            boolean isNoEco = noEcoStaff != null && noEcoStaff.contains(staffName);

            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                boolean isMain = floor.isMainBuilding;
                boolean needSingle = (hasMainSingles && isMain) || (hasAnnexSingles && !isMain);
                boolean needTwin = (hasMainTwins && isMain) || (hasAnnexTwins && !isMain);
                // ★修正: noEcoStaffの場合はECO変数を作成しない
                boolean needEco = !isNoEco
                        && ((hasMainWork && isMain) || (hasAnnexWork && !isMain))
                        && floor.ecoRooms > 0;

                if (!needSingle && !needTwin && !needEco) continue;

                // シングル変数
                if (needSingle) {
                    for (Map.Entry<String, Integer> entry : floor.roomCounts.entrySet()) {
                        String roomType = entry.getKey();
                        if ((isMain && isMainTwin(roomType)) || (!isMain && isAnnexTwin(roomType))) continue;
                        String varName = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        xVars.put(varName, model.newIntVar(0, entry.getValue(), varName));
                    }
                }

                // ツイン変数
                if (needTwin) {
                    int twinSupply = floor.roomCounts.entrySet().stream()
                            .filter(e -> (isMain && isMainTwin(e.getKey())) || (!isMain && isAnnexTwin(e.getKey())))
                            .mapToInt(Map.Entry::getValue).sum();
                    if (twinSupply > 0) {
                        String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                        twinVars.put(tVarName, model.newIntVar(0, twinSupply, tVarName));
                    }
                }

                // ECO変数
                if (needEco) {
                    String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                    ecoVars.put(eVarName, model.newIntVar(0, floor.ecoRooms, eVarName));
                }

                // フロア使用変数
                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (!yVars.containsKey(yVarName)) {
                    yVars.put(yVarName, model.newBoolVar(yVarName));
                }
            }
        }

        // === ツイン供給制約: 各フロアのツイン合計 ≤ 供給数 ===
        for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
            boolean isMain = floor.isMainBuilding;
            int twinSupply = floor.roomCounts.entrySet().stream()
                    .filter(e -> (isMain && isMainTwin(e.getKey())) || (!isMain && isAnnexTwin(e.getKey())))
                    .mapToInt(Map.Entry::getValue).sum();
            if (twinSupply <= 0) continue;

            List<IntVar> vars = new ArrayList<>();
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                String tVarName = String.format("t_%s_%d", si.staff.name, floor.floorNumber);
                if (twinVars.containsKey(tVarName)) vars.add(twinVars.get(tVarName));
            }
            if (!vars.isEmpty()) {
                model.addLessOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), twinSupply);
            }
        }

        // === ツイン目標制約: 各スタッフのツイン合計 = 設定値（ハード制約） ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            TwinAssignment ta = twinPattern.get(staffName);
            if (ta == null) continue;

            if (ta.mainTwinRooms > 0) {
                List<IntVar> mainTwinVarsList = new ArrayList<>();
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) mainTwinVarsList.add(twinVars.get(tVarName));
                }
                if (!mainTwinVarsList.isEmpty()) {
                    model.addEquality(LinearExpr.sum(mainTwinVarsList.toArray(new IntVar[0])), ta.mainTwinRooms);
                }
            }

            if (ta.annexTwinRooms > 0) {
                List<IntVar> annexTwinVarsList = new ArrayList<>();
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) annexTwinVarsList.add(twinVars.get(tVarName));
                }
                if (!annexTwinVarsList.isEmpty()) {
                    model.addEquality(LinearExpr.sum(annexTwinVarsList.toArray(new IntVar[0])), ta.annexTwinRooms);
                }
            }
        }

        // === シングル供給制約: 各フロアの部屋数を超えない ===
        for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
            for (Map.Entry<String, Integer> entry : floor.roomCounts.entrySet()) {
                String roomType = entry.getKey();
                if ((floor.isMainBuilding && isMainTwin(roomType)) ||
                        (!floor.isMainBuilding && isAnnexTwin(roomType))) continue;

                List<IntVar> vars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                    String vn = String.format("x_%s_%d_%s", si.staff.name, floor.floorNumber, roomType);
                    if (xVars.containsKey(vn)) vars.add(xVars.get(vn));
                }
                if (!vars.isEmpty()) {
                    model.addLessOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), entry.getValue());
                }
            }
        }

        // === ★★必須清掃制約: 必須部屋・フロアぶんの室数を該当フロアへ必ず配る（ハード） ===
        // 「必須清掃設定」で指定された部屋・フロア分の室数下限を各フロアに課す。
        // どの部屋番号を取るかは RoomNumberAssigner が必須部屋優先で確定するため、
        // ここでは「該当フロア・該当区分に必要数以上を配る」ことだけを保証すればよい。
        // 未設定時（null）は何も追加せず、従来動作と完全に同一。
        addRequiredCleaningConstraints(model, buildingData, staffList, xVars, twinVars);

        // === ソフト制約: スタッフのシングル目標値 ===
        List<IntVar> shortageVars = new ArrayList<>();
        Map<String, IntVar> staffShortageVars = new HashMap<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;
            if (dist == null) continue;

            if (dist.mainSingleAssignedRooms > 0) {
                List<IntVar> mainVars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                    for (String roomType : floor.roomCounts.keySet()) {
                        if (isMainTwin(roomType)) continue;
                        String xVarName = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        if (xVars.containsKey(xVarName)) mainVars.add(xVars.get(xVarName));
                    }
                }
                if (!mainVars.isEmpty()) {
                    IntVar sum = model.newIntVar(0, 1000, "sum_main_" + staffName);
                    model.addEquality(sum, LinearExpr.sum(mainVars.toArray(new IntVar[0])));
                    IntVar shortage = model.newIntVar(0, dist.mainSingleAssignedRooms, "short_main_" + staffName);
                    IntVar diff = model.newIntVar(-1000, 1000, "diff_main_" + staffName);
                    model.addEquality(diff, LinearExpr.newBuilder()
                            .addTerm(sum, -1).add(dist.mainSingleAssignedRooms).build());
                    model.addMaxEquality(shortage, new IntVar[]{diff, model.newConstant(0)});
                    shortageVars.add(shortage);
                    staffShortageVars.put(staffName + "_main", shortage);
                }
            }

            if (dist.annexSingleAssignedRooms > 0) {
                List<IntVar> annexVars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                    for (String roomType : floor.roomCounts.keySet()) {
                        if (isAnnexTwin(roomType)) continue;
                        String xVarName = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        if (xVars.containsKey(xVarName)) annexVars.add(xVars.get(xVarName));
                    }
                }
                if (!annexVars.isEmpty()) {
                    IntVar sum = model.newIntVar(0, 1000, "sum_annex_" + staffName);
                    model.addEquality(sum, LinearExpr.sum(annexVars.toArray(new IntVar[0])));
                    IntVar shortage = model.newIntVar(0, dist.annexSingleAssignedRooms, "short_annex_" + staffName);
                    IntVar diff = model.newIntVar(-1000, 1000, "diff_annex_" + staffName);
                    model.addEquality(diff, LinearExpr.newBuilder()
                            .addTerm(sum, -1).add(dist.annexSingleAssignedRooms).build());
                    model.addMaxEquality(shortage, new IntVar[]{diff, model.newConstant(0)});
                    shortageVars.add(shortage);
                    staffShortageVars.put(staffName + "_annex", shortage);
                }
            }
        }

        // === フロア担当リンク制約（ツイン+シングル+ECO統合） ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (!yVars.containsKey(yVarName)) continue;

                List<IntVar> allRoomVars = new ArrayList<>();
                // シングル
                for (String rt : floor.roomCounts.keySet()) {
                    if ((floor.isMainBuilding && isMainTwin(rt)) ||
                            (!floor.isMainBuilding && isAnnexTwin(rt))) continue;
                    String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                    if (xVars.containsKey(vn)) allRoomVars.add(xVars.get(vn));
                }
                // ツイン
                String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                if (twinVars.containsKey(tVarName)) allRoomVars.add(twinVars.get(tVarName));
                // ECO
                String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) allRoomVars.add(ecoVars.get(eVarName));

                if (!allRoomVars.isEmpty()) {
                    IntVar total = model.newIntVar(0, 1000, "total_" + staffName + "_" + floor.floorNumber);
                    model.addEquality(total, LinearExpr.sum(allRoomVars.toArray(new IntVar[0])));
                    BoolVar yVar = yVars.get(yVarName);
                    model.addGreaterThan(total, 0).onlyEnforceIf(yVar);
                    model.addEquality(total, 0).onlyEnforceIf(yVar.not());
                }
            }
        }

        // === ★★追加: リネン庫フロア制約（ハード） ===
        // 各リネン庫担当スタッフが、自身の清掃フロア（y=1のフロア）の中から
        // 要求階数ぶんのリネン庫フロアを、他スタッフと重複せずに必ず確保できることを保証する。
        // l_s_f = 1 ⇔ スタッフsがフロアfのリネン庫を担当
        //   制約1: l_s_f → y_s_f（リネン庫フロアは清掃担当フロアであること）
        //   制約2: Σf l_s_f = 要求階数（ハード制約）
        //   制約3: Σs l_s_f ≤ 1（各フロアのリネン庫担当は1人まで）
        // 実際のリネン庫フロアの確定は従来どおり後処理（assignLinenClosetFloors）が行う。
        // 本制約により実現可能なレイアウトのみが解となるため、後処理のマッチングは必ず全要求を満たせる。
        Map<String, List<BoolVar>> floorLinenVars = new HashMap<>();  // floorNumber文字列 → 当該フロアのl変数群
        // ★通常清掃優先: 「リネン庫階なのに通常清掃が0室（ECOのみ）」を表すペナルティ変数（ソフト制約）
        List<BoolVar> linenEcoOnlyVars = new ArrayList<>();
        if (linenFloorDemand != null && !linenFloorDemand.isEmpty()) {
            // ★★追加: リネン庫対象階が設定されている場合、対象外のフロアにはリネン庫変数を作らない
            //   （対象階のみがリネン庫担当フロアの候補になる。未設定時は従来どおり全フロア）
            final Set<Integer> linenTargetSet = AdaptiveRoomOptimizer.getLinenTargetFloors();
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                String staffName = staffInfo.staff.name;
                Integer demand = linenFloorDemand.get(staffName);
                if (demand == null || demand <= 0) continue;

                List<BoolVar> staffLinenVars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                    // ★★追加: 対象外フロアはリネン庫候補にしない
                    if (linenTargetSet != null && !linenTargetSet.contains(floor.floorNumber)) continue;
                    String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                    BoolVar yVar = yVars.get(yVarName);
                    if (yVar == null) continue;

                    BoolVar lVar = model.newBoolVar(
                            String.format("l_%s_%d", staffName, floor.floorNumber));
                    model.addImplication(lVar, yVar);  // リネン庫フロアは清掃フロアであること

                    // ★通常清掃優先: リネン庫階ではなるべく通常清掃（シングル等・ツイン）を1室以上持たせる。
                    //   通常清掃合計 + p ≥ l （通常清掃0室のままリネン庫階にすると p=1 となりペナルティ）
                    BoolVar ecoOnlyVar = model.newBoolVar(
                            String.format("lEcoOnly_%s_%d", staffName, floor.floorNumber));
                    LinearExprBuilder normalOrPenalty = LinearExpr.newBuilder();
                    for (String rt : floor.roomCounts.keySet()) {
                        if ((floor.isMainBuilding && isMainTwin(rt)) ||
                                (!floor.isMainBuilding && isAnnexTwin(rt))) continue;
                        String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                        if (xVars.containsKey(vn)) normalOrPenalty.addTerm(xVars.get(vn), 1);
                    }
                    String linenTwinVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(linenTwinVarName)) {
                        normalOrPenalty.addTerm(twinVars.get(linenTwinVarName), 1);
                    }
                    normalOrPenalty.addTerm(ecoOnlyVar, 1);
                    normalOrPenalty.addTerm(lVar, -1);
                    model.addGreaterOrEqual(normalOrPenalty.build(), 0);
                    linenEcoOnlyVars.add(ecoOnlyVar);
                    staffLinenVars.add(lVar);
                    floorLinenVars.computeIfAbsent(String.valueOf(floor.floorNumber),
                            k -> new ArrayList<>()).add(lVar);
                }

                if (staffLinenVars.isEmpty()) {
                    LOGGER.warning(String.format(
                            "リネン庫制約: %s のフロア変数が存在しないため制約を適用できません（要求: %d階分）",
                            staffName, demand));
                    continue;
                }

                model.addEquality(
                        LinearExpr.sum(staffLinenVars.toArray(new BoolVar[0])), demand);
                LOGGER.info(String.format(
                        "リネン庫制約: %s に重複なし%d階分のリネン庫フロア確保をハード制約として追加",
                        staffName, demand));
            }

            // 各フロアのリネン庫担当は1人まで
            for (Map.Entry<String, List<BoolVar>> entry : floorLinenVars.entrySet()) {
                List<BoolVar> varsOnFloor = entry.getValue();
                if (varsOnFloor.size() >= 2) {
                    model.addLessOrEqual(
                            LinearExpr.sum(varsOnFloor.toArray(new BoolVar[0])), 1);
                }
            }
        }

        // === フロア制限（建物別）+ 緩和設定適用 ===
        // "1人だけ3フロア許可"用のextended変数（本館・別館それぞれ最大1人）
        List<BoolVar> extendedMainVars  = new ArrayList<>();
        List<BoolVar> extendedAnnexVars = new ArrayList<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            int maxMainFloors  = 2;
            int maxAnnexFloors = 2;

            // 業者/リライアンス: RelaxationConfigのvendorMaxFloorsを適用
            AdaptiveRoomOptimizer.PointConstraint constraint = config.pointConstraints.get(staffName);
            boolean isVendor = false;
            if (constraint != null) {
                String type = constraint.constraintType;
                if (type.contains("業者") || type.contains("リライアンス")) {
                    maxMainFloors  = relaxConfig.vendorMaxFloors;
                    maxAnnexFloors = relaxConfig.vendorMaxFloors;
                    isVendor = true;
                }
            }

            // 大浴清掃スタッフのフロア制限
            boolean isBathStaff = staffInfo.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE;
            if (isBathStaff) {
                if (relaxConfig.releaseBathFloorLimit) {
                    // Step1_7/Step2以降: 大浴スタッフも最大2フロアまで許可
                    maxMainFloors  = Math.min(maxMainFloors, 2);
                    maxAnnexFloors = Math.min(maxAnnexFloors, 2);
                    LOGGER.info(String.format("大浴スタッフ %s: フロア制限緩和（最大2フロア%s）", staffName,
                            relaxConfig.bathSecondFloorEcoOnly ? "・2フロア目はECO専用" : ""));
                } else {
                    // Step1: 大浴スタッフは1フロアのみ（業者設定を上書き）
                    maxMainFloors  = 1;
                    maxAnnexFloors = 1;
                }
            }

            // 本館＋別館の両方担当の場合は各1フロアに制限（絶対制約）
            // ★重要: 分離config(config)ではなく元のconfig(originalConfig)で判定する
            // （分離後は片側が0になるため、元情報で両方担当かを正しく判定する必要がある）
            Map<String, NormalRoomDistributionDialog.StaffDistribution> origDistMap =
                    (originalConfig != null && originalConfig.roomDistribution != null)
                            ? originalConfig.roomDistribution
                            : (config.roomDistribution != null ? config.roomDistribution : null);
            NormalRoomDistributionDialog.StaffDistribution origDist =
                    origDistMap != null ? origDistMap.get(staffName) : null;
            if (origDist != null) {
                int mainR  = origDist.mainSingleAssignedRooms + origDist.mainTwinAssignedRooms;
                int annexR = origDist.annexSingleAssignedRooms + origDist.annexTwinAssignedRooms;
                if (mainR > 0 && annexR > 0) {
                    maxMainFloors  = Math.min(maxMainFloors, 1);
                    maxAnnexFloors = Math.min(maxAnnexFloors, 1);
                }
            }

            // yVarsを本館・別館に仕分け
            List<BoolVar> mainYVarsList  = new ArrayList<>();
            List<BoolVar> annexYVarsList = new ArrayList<>();
            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (!yVars.containsKey(yVarName)) continue;
                if (floor.isMainBuilding) mainYVarsList.add(yVars.get(yVarName));
                else                      annexYVarsList.add(yVars.get(yVarName));
            }

            // "1人だけ3フロア許可"の適用対象:
            //   業者・リライアンス以外 かつ 大浴スタッフ以外 かつ maxFloors==2 のスタッフ
            boolean eligibleMain  = !isVendor && !isBathStaff && maxMainFloors  == 2;
            boolean eligibleAnnex = !isVendor && !isBathStaff && maxAnnexFloors == 2;

            if (relaxConfig.allowOneStaffThreeFloors && eligibleMain && !mainYVarsList.isEmpty()) {
                // このスタッフが「3フロア担当スタッフ」に選ばれた場合、maxFloors=3を許可
                BoolVar extMain = model.newBoolVar("ext_main_" + staffName);
                extendedMainVars.add(extMain);
                // sum(mainY) ≤ 2 + extMain  （extMain=1なら3フロアOK、0なら2フロアまで）
                model.addLessOrEqual(
                        LinearExpr.sum(mainYVarsList.toArray(new BoolVar[0])),
                        LinearExpr.newBuilder().add(2).addTerm(extMain, 1).build());
            } else if (!mainYVarsList.isEmpty()) {
                model.addLessOrEqual(
                        LinearExpr.sum(mainYVarsList.toArray(new BoolVar[0])), maxMainFloors);
            }

            if (relaxConfig.allowOneStaffThreeFloors && eligibleAnnex && !annexYVarsList.isEmpty()) {
                BoolVar extAnnex = model.newBoolVar("ext_annex_" + staffName);
                extendedAnnexVars.add(extAnnex);
                model.addLessOrEqual(
                        LinearExpr.sum(annexYVarsList.toArray(new BoolVar[0])),
                        LinearExpr.newBuilder().add(2).addTerm(extAnnex, 1).build());
            } else if (!annexYVarsList.isEmpty()) {
                model.addLessOrEqual(
                        LinearExpr.sum(annexYVarsList.toArray(new BoolVar[0])), maxAnnexFloors);
            }
        }

        // 本館・別館それぞれで「3フロア担当スタッフ」は最大1人に限定
        if (relaxConfig.allowOneStaffThreeFloors) {
            if (extendedMainVars.size() >= 2) {
                model.addLessOrEqual(LinearExpr.sum(extendedMainVars.toArray(new BoolVar[0])), 1);
                LOGGER.info("本館: 3フロア担当スタッフを最大1人に制限");
            }
            if (extendedAnnexVars.size() >= 2) {
                model.addLessOrEqual(LinearExpr.sum(extendedAnnexVars.toArray(new BoolVar[0])), 1);
                LOGGER.info("別館: 3フロア担当スタッフを最大1人に制限");
            }
        }

        // === フロアあたりスタッフ数制限（統合版） ===
        for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
            List<BoolVar> staffOnFloor = new ArrayList<>();
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                String yVarName = String.format("y_%s_%d", staffInfo.staff.name, floor.floorNumber);
                if (yVars.containsKey(yVarName)) {
                    staffOnFloor.add(yVars.get(yVarName));
                }
            }
            if (!staffOnFloor.isEmpty()) {
                model.addLessOrEqual(
                        LinearExpr.sum(staffOnFloor.toArray(new BoolVar[0])),
                        maxStaffPerFloor);
            }
        }

        // === ECO供給制約: 各フロアのECO合計 ≤ ECO供給数 ===
        for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
            if (floor.ecoRooms <= 0) continue;

            List<IntVar> vars = new ArrayList<>();
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                String eVarName = String.format("e_%s_%d", si.staff.name, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) vars.add(ecoVars.get(eVarName));
            }
            if (!vars.isEmpty()) {
                model.addLessOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), floor.ecoRooms);
            }
        }

        // === ECOフロアリンク制約: ECOは担当フロア（y=1）からのみ割り振り可能 ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                if (!ecoVars.containsKey(eVarName)) continue;

                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (yVars.containsKey(yVarName)) {
                    // e_s_f ≤ ecoRooms * y_s_f（y=0ならECO=0）
                    model.addLessOrEqual(ecoVars.get(eVarName),
                            LinearExpr.term(yVars.get(yVarName), floor.ecoRooms));
                }
            }
        }

        // === 指定階制約: 各指定階で最低1部屋の通常清掃（シングル or ツイン）を取る ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;
            if (dist == null || dist.preferredFloors == null || dist.preferredFloors.isEmpty()) continue;

            LOGGER.info(String.format("指定階制約: %s → 指定階=%s（各階で通常清掃≥1）", staffName, dist.getPreferredFloorsText()));

            for (int preferredFloor : dist.preferredFloors) {
                // 指定階に対応するフロアを探す
                for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                    int actualFloorNumber = !floor.isMainBuilding && floor.floorNumber > 20
                            ? floor.floorNumber - 20
                            : floor.floorNumber;

                    if (actualFloorNumber != preferredFloor) continue;

                    // このフロアの通常清掃変数（シングル＋ツイン）を集める
                    List<IntVar> normalVars = new ArrayList<>();
                    for (String roomType : floor.roomCounts.keySet()) {
                        if ((floor.isMainBuilding && isMainTwin(roomType)) ||
                                (!floor.isMainBuilding && isAnnexTwin(roomType))) continue;
                        String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        if (xVars.containsKey(vn)) normalVars.add(xVars.get(vn));
                    }
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) normalVars.add(twinVars.get(tVarName));

                    // 通常清掃の合計 ≥ 1 を強制
                    if (!normalVars.isEmpty()) {
                        model.addGreaterOrEqual(
                                LinearExpr.sum(normalVars.toArray(new IntVar[0])), 1);
                        LOGGER.info(String.format("  → %s: %s%dFで通常清掃≥1を強制",
                                staffName, floor.isMainBuilding ? "本館" : "別館", actualFloorNumber));
                    }
                }
            }
        }

        // === ★追加: 指定部屋制約: スタッフごとの「必ず清掃する部屋」がある階で、その室数ぶんの通常清掃を取る（ハード） ===
        // CP-SATは階ごとの室数だけを決めるため、ここでは指定部屋のある階に指定室数以上を確保する。
        // どの部屋番号を取るかは部屋番号確定時（RoomNumberAssigner）に同じ階の中の入れ替えで合わせる。
        // 本館はタイプ不問の合計、別館はシングル等（S・D同枠）とツインを分けて数える。
        // 指定部屋は必ず清掃する部屋のため、フロア全体でも「必須清掃＋指定部屋」の室数以上を割り振る。
        Map<String, List<FileProcessor.Room>> specifiedRoomsByStaff =
                AdaptiveRoomOptimizer.getStaffSpecifiedRooms();
        if (!specifiedRoomsByStaff.isEmpty()) {
            Set<String> baseRequiredRooms = AdaptiveRoomOptimizer.getRequiredCleaningRooms();
            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                int extraNormal = 0;  // 必須清掃に含まれない指定部屋（シングル等。本館は全タイプ）
                int extraTwin = 0;    // 必須清掃に含まれない指定部屋（別館ツイン）

                for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                    String staffName = staffInfo.staff.name;
                    List<FileProcessor.Room> specified = specifiedRoomsByStaff.get(staffName);
                    if (specified == null) continue;

                    int needNormal = 0, needTwin = 0;
                    for (FileProcessor.Room room : specified) {
                        if (room.floor != floor.floorNumber) continue;
                        boolean twin = !floor.isMainBuilding && isAnnexTwin(room.roomType);
                        if (twin) needTwin++; else needNormal++;
                        if (!baseRequiredRooms.contains(room.roomNumber)) {
                            if (twin) extraTwin++; else extraNormal++;
                        }
                    }
                    if (needNormal == 0 && needTwin == 0) continue;

                    List<IntVar> normalVars = new ArrayList<>();
                    for (String roomType : floor.roomCounts.keySet()) {
                        if (!floor.isMainBuilding && isAnnexTwin(roomType)) continue;
                        String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        if (xVars.containsKey(vn)) normalVars.add(xVars.get(vn));
                    }
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    IntVar twinVar = twinVars.get(tVarName);
                    // 本館はツインもタイプ不問の合計に含める
                    if (floor.isMainBuilding && twinVar != null) normalVars.add(twinVar);

                    String floorLabel = floor.isMainBuilding
                            ? "本館" + floor.floorNumber + "F"
                            : "別館" + (floor.floorNumber > 20 ? floor.floorNumber - 20 : floor.floorNumber) + "F";
                    if (needNormal > 0) {
                        if (normalVars.isEmpty()) {
                            LOGGER.warning(String.format("指定部屋制約: %s は%sに割り当て可能な変数がないため適用できません",
                                    staffName, floorLabel));
                        } else {
                            model.addGreaterOrEqual(
                                    LinearExpr.sum(normalVars.toArray(new IntVar[0])), needNormal);
                            LOGGER.info(String.format("指定部屋制約: %s %s 通常清掃 ≥ %d室（ハード）",
                                    staffName, floorLabel, needNormal));
                        }
                    }
                    if (needTwin > 0) {
                        if (twinVar == null) {
                            LOGGER.warning(String.format("指定部屋制約: %s は%sにツインの変数がないため適用できません",
                                    staffName, floorLabel));
                        } else {
                            model.addGreaterOrEqual(twinVar, needTwin);
                            LOGGER.info(String.format("指定部屋制約: %s %s ツイン ≥ %d室（ハード）",
                                    staffName, floorLabel, needTwin));
                        }
                    }
                }

                // フロア全体: 必須清掃の室数に、必須清掃に含まれない指定部屋ぶんを上乗せする
                if (extraNormal > 0) {
                    int base = 0;
                    int supply = 0;
                    if (floor.isMainBuilding) {
                        if (requiredMainNormalByFloor != null) {
                            base = requiredMainNormalByFloor.getOrDefault(floor.floorNumber, 0);
                        }
                        supply = floor.roomCounts.values().stream().mapToInt(Integer::intValue).sum();
                    } else {
                        Map<String, Integer> reqByType = requiredAnnexSinglesByFloorType != null
                                ? requiredAnnexSinglesByFloorType.get(floor.floorNumber) : null;
                        if (reqByType != null) {
                            base = reqByType.values().stream().mapToInt(Integer::intValue).sum();
                        }
                        for (Map.Entry<String, Integer> en : floor.roomCounts.entrySet()) {
                            if (!isAnnexTwin(en.getKey())) supply += en.getValue();
                        }
                    }
                    List<IntVar> vars = new ArrayList<>();
                    for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                        for (String roomType : floor.roomCounts.keySet()) {
                            if (!floor.isMainBuilding && isAnnexTwin(roomType)) continue;
                            String vn = String.format("x_%s_%d_%s", si.staff.name, floor.floorNumber, roomType);
                            if (xVars.containsKey(vn)) vars.add(xVars.get(vn));
                        }
                        if (floor.isMainBuilding) {
                            String tvn = String.format("t_%s_%d", si.staff.name, floor.floorNumber);
                            if (twinVars.containsKey(tvn)) vars.add(twinVars.get(tvn));
                        }
                    }
                    int bound = Math.min(base + extraNormal, supply);
                    if (bound > 0 && !vars.isEmpty()) {
                        model.addGreaterOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), bound);
                    }
                }
                if (extraTwin > 0) {
                    int base = requiredAnnexTwinsByFloor != null
                            ? requiredAnnexTwinsByFloor.getOrDefault(floor.floorNumber, 0) : 0;
                    int supply = 0;
                    for (Map.Entry<String, Integer> en : floor.roomCounts.entrySet()) {
                        if (isAnnexTwin(en.getKey())) supply += en.getValue();
                    }
                    List<IntVar> vars = new ArrayList<>();
                    for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                        String tvn = String.format("t_%s_%d", si.staff.name, floor.floorNumber);
                        if (twinVars.containsKey(tvn)) vars.add(twinVars.get(tvn));
                    }
                    int bound = Math.min(base + extraTwin, supply);
                    if (bound > 0 && !vars.isEmpty()) {
                        model.addGreaterOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), bound);
                    }
                }
            }
        }

        // === ★追加: 除外階制約: スタッフごとの「割り振らない階」では通常清掃を0にする（ハード） ===
        // 対象は通常清掃（シングル等＋ツイン）のみ。ECOは除外階でも割り振ってよい（仕様）。
        // そのためフロア使用変数 y は固定せず、通常清掃の変数だけを0にする。
        // 指定階と同じく実際の階数で照合する（本館・別館の同じ階数の両方に効く）。
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;
            if (dist == null || dist.excludedFloors == null || dist.excludedFloors.isEmpty()) continue;

            LOGGER.info(String.format("除外階制約: %s → 除外階=%s（通常清掃=0、ECOは可）", staffName, dist.getExcludedFloorsText()));

            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                int actualFloorNumber = !floor.isMainBuilding && floor.floorNumber > 20
                        ? floor.floorNumber - 20
                        : floor.floorNumber;
                if (!dist.excludedFloors.contains(actualFloorNumber)) continue;

                // このフロアの通常清掃変数（シングル等＋ツイン）をすべて0にする
                for (String roomType : floor.roomCounts.keySet()) {
                    if ((floor.isMainBuilding && isMainTwin(roomType)) ||
                            (!floor.isMainBuilding && isAnnexTwin(roomType))) continue;
                    String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                    if (xVars.containsKey(vn)) model.addEquality(xVars.get(vn), 0);
                }
                String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                if (twinVars.containsKey(tVarName)) model.addEquality(twinVars.get(tVarName), 0);
            }
        }

        // === ★追加: 除外タイプ（ソフト制約）: スタッフごとの「割り振らない部屋タイプ」（建物別）===
        // 対象は通常清掃のみ（ECOは対象外）。除外タイプの室数にペナルティを掛け、できるだけ0にする。
        // ハード制約にはしない（守れない場合は除外を緩めて割り振る仕様）。
        // フロア内でこのスタッフの除外タイプの室数が0であれば、そのタイプの部屋は同じフロアの
        // 他スタッフ（または未割り当て）に回るため、部屋番号確定時（RoomNumberAssigner）の
        // 同一フロア内交換で実際に除外タイプを避けられる。
        // ※別館ツインはスタッフごとの室数が画面入力で固定（ハード）のため対象外。
        List<IntVar> excludedTypeVars = new ArrayList<>();
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ?
                            config.roomDistribution.get(staffName) : null;
            if (dist == null || dist.excludedRoomTypes == null || dist.excludedRoomTypes.isEmpty()) continue;

            LOGGER.info(String.format("除外タイプ（ソフト）: %s → %s", staffName, dist.getExcludedRoomTypesText()));

            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                // 禁煙/喫煙/電子タバコ（本館のみ）: 階の部屋がすべて除外区分なら、その階の通常清掃すべてが対象
                boolean smokingExcludedFloor = floor.isMainBuilding
                        && AdaptiveRoomOptimizer.isMainFloorFullySmokingExcluded(
                                floor.floorNumber, dist.excludedRoomTypes);
                for (String roomType : floor.roomCounts.keySet()) {
                    if (!smokingExcludedFloor
                            && !dist.isRoomTypeExcluded(floor.isMainBuilding, roomType)) continue;
                    String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                    if (xVars.containsKey(vn)) excludedTypeVars.add(xVars.get(vn));
                }
            }
        }

        // === チェックアウト専用制約: 跨ぎスタッフの指定建物はroomStatus=2の室数以内 ===
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            boolean mainCheckoutOnly = checkoutMainStaff != null && checkoutMainStaff.contains(staffName);
            boolean annexCheckoutOnly = checkoutAnnexStaff != null && checkoutAnnexStaff.contains(staffName);

            if (mainCheckoutOnly) {
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                    List<IntVar> floorVars = new ArrayList<>();
                    for (String rt : floor.roomCounts.keySet()) {
                        if (isMainTwin(rt)) continue;
                        String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                        if (xVars.containsKey(vn)) floorVars.add(xVars.get(vn));
                    }
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) floorVars.add(twinVars.get(tVarName));
                    String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                    if (ecoVars.containsKey(eVarName)) floorVars.add(ecoVars.get(eVarName));
                    if (!floorVars.isEmpty()) {
                        model.addLessOrEqual(
                                LinearExpr.sum(floorVars.toArray(new IntVar[0])),
                                floor.checkoutRooms);
                        LOGGER.info(String.format("チェックアウト専用制約: %s 本館%dF ≤ %d室(checkout)",
                                staffName, floor.floorNumber, floor.checkoutRooms));
                    }
                }
            }

            if (annexCheckoutOnly) {
                for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                    List<IntVar> floorVars = new ArrayList<>();
                    for (String rt : floor.roomCounts.keySet()) {
                        if (isAnnexTwin(rt)) continue;
                        String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                        if (xVars.containsKey(vn)) floorVars.add(xVars.get(vn));
                    }
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) floorVars.add(twinVars.get(tVarName));
                    String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                    if (ecoVars.containsKey(eVarName)) floorVars.add(ecoVars.get(eVarName));
                    if (!floorVars.isEmpty()) {
                        model.addLessOrEqual(
                                LinearExpr.sum(floorVars.toArray(new IntVar[0])),
                                floor.checkoutRooms);
                        LOGGER.info(String.format("チェックアウト専用制約: %s 別館%dF ≤ %d室(checkout)",
                                staffName, floor.floorNumber - 20, floor.checkoutRooms));
                    }
                }
            }
        }

        // === ECO目標制約（フロア単位・CP-SAT自由配分版） ===
        // ★修正: スタッフごとのECO事前割り当て数による上限・shortageを廃止。
        // ECOはフロアの供給制約（上のECO供給制約）の中でCP-SATが自由に配分する。
        // 目的関数では各フロアの未割当ECO室数を最小化する。
        List<IntVar> ecoShortageVars = new ArrayList<>();
        // ★不足箇所表示: ECO不足の階を特定できるよう、階→shortage変数のマップも保持
        Map<Integer, IntVar> floorEcoShortByFloor = new LinkedHashMap<>();

        for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
            if (floor.ecoRooms <= 0) continue;

            // フロアの割り当て済みECO合計
            List<IntVar> floorEcoVarsList = new ArrayList<>();
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                String eVarName = String.format("e_%s_%d", staffInfo.staff.name, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) floorEcoVarsList.add(ecoVars.get(eVarName));
            }
            if (floorEcoVarsList.isEmpty()) continue;

            // floorEcoSum = 各スタッフのECO合計
            IntVar floorEcoSum = model.newIntVar(0, floor.ecoRooms,
                    "floor_eco_sum_" + floor.floorNumber);
            model.addEquality(floorEcoSum,
                    LinearExpr.sum(floorEcoVarsList.toArray(new IntVar[0])));

            // 未割当ECO = supply - assigned（ソフト制約、目的関数で最小化）
            IntVar floorEcoShort = model.newIntVar(0, floor.ecoRooms,
                    "floor_eco_short_" + floor.floorNumber);
            model.addEquality(floorEcoShort, LinearExpr.newBuilder()
                    .add(floor.ecoRooms).addTerm(floorEcoSum, -1).build());
            ecoShortageVars.add(floorEcoShort);
            floorEcoShortByFloor.put(floor.floorNumber, floorEcoShort);  // ★不足箇所表示
        }

        // staffEcoShortageVars は使わないが後続コードとの互換性のため空Mapを定義
        Map<String, IntVar> staffEcoShortageVars = new HashMap<>();

        // === ★追加: スタッフごとのECO上限制約（通常清掃割り振り設定のECO上限列） ===
        // ecoUpperLimit: -1=上限なし（制約を追加しない）、0以上=そのスタッフのECO合計 ≤ 上限値
        // ECO未割当はソフト制約（floorEcoShort）で吸収されるため、この上限で解なしにはならない
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ? config.roomDistribution.get(staffName) : null;
            if (dist == null || dist.ecoUpperLimit < 0) continue;

            List<IntVar> staffEcoList = new ArrayList<>();
            for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) staffEcoList.add(ecoVars.get(eVarName));
            }
            if (staffEcoList.isEmpty()) continue;

            model.addLessOrEqual(
                    LinearExpr.sum(staffEcoList.toArray(new IntVar[0])),
                    dist.ecoUpperLimit);
            LOGGER.info(String.format("ECO上限制約: %s ECO合計 ≤ %d室", staffName, dist.ecoUpperLimit));
        }

        // === ★Step1_7: 大浴清掃スタッフの通常清掃部屋を1フロアに限定（2フロア目はECO専用） ===
        // 「通常清掃（＋ECO）1フロア＋ECO専用のもう1フロア」の形のみを許可するハード制約。
        // 通常清掃変数（シングル＋ツイン）が存在する階の数を建物ごとに1以下へ制限することで、
        // y=2フロア目には自動的にECOしか置けなくなる。階番号・室数には依存しない汎用制約。
        if (relaxConfig.bathSecondFloorEcoOnly && relaxConfig.releaseBathFloorLimit) {
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                if (staffInfo.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
                String staffName = staffInfo.staff.name;

                List<BoolVar> mainNormalFloorVars  = new ArrayList<>();
                List<BoolVar> annexNormalFloorVars = new ArrayList<>();

                for (AdaptiveRoomOptimizer.FloorInfo floor : allFloors) {
                    // この階の通常清掃変数（シングル＋ツイン）を収集
                    List<IntVar> normalVars = new ArrayList<>();
                    for (String roomType : floor.roomCounts.keySet()) {
                        String xVarName = String.format("x_%s_%d_%s", staffName, floor.floorNumber, roomType);
                        if (xVars.containsKey(xVarName)) normalVars.add(xVars.get(xVarName));
                    }
                    String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                    if (twinVars.containsKey(tVarName)) normalVars.add(twinVars.get(tVarName));
                    if (normalVars.isEmpty()) continue;

                    // hasNormal=0 ならこの階の通常清掃は0室（ECOのみ可）
                    BoolVar hasNormal = model.newBoolVar(
                            String.format("bath_normal_%s_%d", staffName, floor.floorNumber));
                    int bigM = Math.max(1, floor.getTotalNormalRooms());
                    model.addLessOrEqual(
                            LinearExpr.sum(normalVars.toArray(new IntVar[0])),
                            LinearExpr.term(hasNormal, bigM));

                    if (floor.isMainBuilding) mainNormalFloorVars.add(hasNormal);
                    else                      annexNormalFloorVars.add(hasNormal);
                }

                // 通常清掃部屋を置ける階は建物ごとに1つまで
                if (mainNormalFloorVars.size() >= 2) {
                    model.addLessOrEqual(
                            LinearExpr.sum(mainNormalFloorVars.toArray(new BoolVar[0])), 1);
                }
                if (annexNormalFloorVars.size() >= 2) {
                    model.addLessOrEqual(
                            LinearExpr.sum(annexNormalFloorVars.toArray(new BoolVar[0])), 1);
                }
            }
        }

        // === 大浴清掃スタッフの2フロア目使用ペナルティ ===
        // 大浴清掃スタッフがECOのために2フロア目を使う場合にペナルティを課す。
        // 優先順位: シングル全室(1000) > ECO全室(100) > 点数差の許容幅超過(30/点) > 1フロアに収める(10)
        // → 点数差が許容幅を超える(1点あたり30)くらいなら2フロア目のECOを取りに行く(コスト10)方が安い
        List<BoolVar> bathSecondFloorVars = new ArrayList<>();
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            if (staffInfo.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;

            String staffName = staffInfo.staff.name;

            // 本館: 大浴清掃スタッフが本館で2フロア目を使っているかを表すBoolVar
            List<BoolVar> mainYVarsList = new ArrayList<>();
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (yVars.containsKey(yVarName)) {
                    mainYVarsList.add(yVars.get(yVarName));
                }
            }
            if (mainYVarsList.size() >= 2) {
                // sum(y_main) >= 2 ならペナルティ変数=1
                // sum(y_main) - 1 >= 1 ↔ sum(y_main) >= 2
                BoolVar bathMain2nd = model.newBoolVar("bath_main_2nd_" + staffName);
                // sum(y) >= 2 ↔ sum(y) - 1 >= 1
                IntVar mainYSum = model.newIntVar(0, mainYVarsList.size(),
                        "main_y_sum_" + staffName);
                model.addEquality(mainYSum,
                        LinearExpr.sum(mainYVarsList.toArray(new BoolVar[0])));
                // bathMain2nd=1 ↔ mainYSum >= 2
                model.addGreaterOrEqual(mainYSum, 2).onlyEnforceIf(bathMain2nd);
                model.addLessOrEqual(mainYSum, 1).onlyEnforceIf(bathMain2nd.not());
                bathSecondFloorVars.add(bathMain2nd);
            }

            // 別館: 同様
            List<BoolVar> annexYVarsList = new ArrayList<>();
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                if (yVars.containsKey(yVarName)) {
                    annexYVarsList.add(yVars.get(yVarName));
                }
            }
            if (annexYVarsList.size() >= 2) {
                BoolVar bathAnnex2nd = model.newBoolVar("bath_annex_2nd_" + staffName);
                IntVar annexYSum = model.newIntVar(0, annexYVarsList.size(),
                        "annex_y_sum_" + staffName);
                model.addEquality(annexYSum,
                        LinearExpr.sum(annexYVarsList.toArray(new BoolVar[0])));
                model.addGreaterOrEqual(annexYSum, 2).onlyEnforceIf(bathAnnex2nd);
                model.addLessOrEqual(annexYSum, 1).onlyEnforceIf(bathAnnex2nd.not());
                bathSecondFloorVars.add(bathAnnex2nd);
            }
        }

        // === ★★ツイン回避: リネン庫付き大浴清掃スタッフの「ツイン清掃あり本館フロア」担当ペナルティ ===
        // リネン庫担当フロアは部屋番号の大きい順に割り当てられるため、本館ツイン（各階の最大番号）を
        // リネン庫付き大浴スタッフが先頭で取得してしまう。その日ツイン清掃のない本館フロアを優先させる。
        // ソフト制約（重み5）: 通常室全室(1000)・ECO全室(100)・大浴1フロア維持(10)より弱く、
        // スコア均等化(1)より強い。ツインなし階で成立する解がない日は従来と同等の解になる。
        List<BoolVar> linenBathTwinFloorVars = new ArrayList<>();
        {
            Set<Integer> twinFloors = collectMainTwinFloors(buildingData);
            if (!twinFloors.isEmpty()) {
                for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                    if (staffInfo.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
                    if (!staffInfo.isLinenClosetCleaning || staffInfo.linenClosetFloorCount <= 0) continue;
                    String staffName = staffInfo.staff.name;
                    for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                        if (!twinFloors.contains(floor.floorNumber)) continue;
                        String yVarName = String.format("y_%s_%d", staffName, floor.floorNumber);
                        if (yVars.containsKey(yVarName)) {
                            linenBathTwinFloorVars.add(yVars.get(yVarName));
                            LOGGER.info(String.format(
                                    "ツイン回避ペナルティ: %s × 本館%dF（ツイン清掃あり）",
                                    staffName, floor.floorNumber));
                        }
                    }
                }
            }
        }

        // === スコア均等化・点数差制約: ECO込み換算スコアでグループ内・グループ間の差を管理 ===
        // スコア = 通常室×10 + ツイン換算値×10 + リネン庫×4 + ECO×2
        // （convertedTotalRoomsと同一ロジック、×10スケールで整数化）
        // グループと許容幅（deadband: 幅内は無罰、超過分のみ重み30/点でペナルティ）:
        //   ①本館通常（制限なし・非大浴・非備品・非またぎ）: グループ内range ≦ 4点
        //   ②別館通常（同上）: グループ内range ≦ 4点
        //   ③大浴場: 各自のスコアが「本館min − reduction×10」から±8点、偏差同士のrange ≦ 2点
        //   ④備品発注: 「所属建物min − 60点」から±8点
        //   ⑤館またぎ: 本館+別館の合計スコアが「別館min − 10点」から±8点
        // ①②③は従来のrange最小化（重み1）も併用し、許容幅内でもなるべく縮める。
        List<IntVar> scoreRangeVars = new ArrayList<>();
        List<IntVar> deadbandExcessVars = new ArrayList<>();  // 許容幅超過分（重み30/点）
        final int GROUP_RANGE_DEADBAND = 4;      // ①②: グループ内rangeの許容幅
        final int OFFSET_DEADBAND = 8;           // ③④⑤: 基準オフセットからの許容幅
        final int BATH_DEV_RANGE_DEADBAND = 2;   // ③: 大浴同士の偏差rangeの許容幅（ECO1室=2点刻み）
        final int DEADBAND_EXCESS_WEIGHT = 30;   // 許容幅超過1点あたりのペナルティ重み

        // ★またぎ・所属建物の判定は建物フィルタ前のoriginalConfigで行う。
        //   本館/別館の個別最適化時、configのroomDistributionは自建物分のみに
        //   フィルタされており、またぎスタッフが片建物専任スタッフに見えるため。
        Map<String, NormalRoomDistributionDialog.StaffDistribution> origDistMap =
                (originalConfig != null && originalConfig.roomDistribution != null)
                        ? originalConfig.roomDistribution
                        : config.roomDistribution;

        // --- ①本館 / ②別館: 制限なし通常スタッフのグループ内均等化 ---
        // 大浴場・備品発注・館またぎは③④⑤で別枠管理するため除外（従来は備品・またぎが混入していた）
        List<IntVar> mainScoreVars = new ArrayList<>();
        List<IntVar> annexScoreVars = new ArrayList<>();
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            if (staffInfo.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
            if (staffInfo.isSuppliesOrder) continue;
            AdaptiveRoomOptimizer.PointConstraint pc = config.pointConstraints.get(staffName);
            if (pc != null && !"制限なし".equals(pc.constraintType)) continue;

            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ? config.roomDistribution.get(staffName) : null;
            if (dist == null) continue;
            NormalRoomDistributionDialog.StaffDistribution origDist =
                    origDistMap != null ? origDistMap.get(staffName) : null;
            if (origDist != null
                    && origDist.mainSingleAssignedRooms + origDist.mainTwinAssignedRooms > 0
                    && origDist.annexSingleAssignedRooms + origDist.annexTwinAssignedRooms > 0) {
                continue;  // ⑤館またぎは別枠
            }
            int mainRooms = dist.mainSingleAssignedRooms + dist.mainTwinAssignedRooms;
            int annexRooms = dist.annexSingleAssignedRooms + dist.annexTwinAssignedRooms;

            if (mainRooms > 0) {
                // baseScore = 通常室×10 + ツイン換算×10 + リネン庫×4
                int baseScore = dist.mainSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(dist.mainTwinAssignedRooms) * 10)
                        + staffInfo.linenClosetFloorCount * 4;
                mainScoreVars.add(buildEcoScoreVar(model, ecoVars, buildingData.mainFloors,
                        staffName, baseScore, "score_main_" + staffName));
                LOGGER.info(String.format("スコア均等化(本館): %s 通常室=%d ツイン=%d baseScore=%d",
                        staffName, dist.mainSingleAssignedRooms, dist.mainTwinAssignedRooms, baseScore));
            } else if (annexRooms > 0) {
                int baseScore = dist.annexSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(dist.annexTwinAssignedRooms) * 10);
                annexScoreVars.add(buildEcoScoreVar(model, ecoVars, buildingData.annexFloors,
                        staffName, baseScore, "score_annex_" + staffName));
                LOGGER.info(String.format("スコア均等化(別館): %s 通常室=%d ツイン=%d baseScore=%d",
                        staffName, dist.annexSingleAssignedRooms, dist.annexTwinAssignedRooms, baseScore));
            }
        }
        // グループ最小スコア（③④⑤の基準値としてグループ1名でも作成する）
        IntVar minMainScore = null;
        IntVar minAnnexScore = null;
        if (!mainScoreVars.isEmpty()) {
            minMainScore = model.newIntVar(0, 20000, "min_score_main");
            model.addMinEquality(minMainScore, mainScoreVars.toArray(new IntVar[0]));
        }
        if (!annexScoreVars.isEmpty()) {
            minAnnexScore = model.newIntVar(0, 20000, "min_score_annex");
            model.addMinEquality(minAnnexScore, annexScoreVars.toArray(new IntVar[0]));
        }
        if (mainScoreVars.size() >= 2) {
            IntVar maxScore = model.newIntVar(0, 20000, "max_score_main");
            model.addMaxEquality(maxScore, mainScoreVars.toArray(new IntVar[0]));
            IntVar rangeVar = model.newIntVar(0, 20000, "range_main");
            model.addEquality(rangeVar, LinearExpr.newBuilder()
                    .addTerm(maxScore, 1).addTerm(minMainScore, -1).build());
            scoreRangeVars.add(rangeVar);
            addDeadbandExcess(model, rangeVar, GROUP_RANGE_DEADBAND, false,
                    "range_main", deadbandExcessVars);
            LOGGER.info("スコア均等化(本館): " + mainScoreVars.size() + "名対象, range≦"
                    + GROUP_RANGE_DEADBAND + "点(超過ペナルティ)+range最小化");
        }
        if (annexScoreVars.size() >= 2) {
            IntVar maxScore = model.newIntVar(0, 20000, "max_score_annex");
            model.addMaxEquality(maxScore, annexScoreVars.toArray(new IntVar[0]));
            IntVar rangeVar = model.newIntVar(0, 20000, "range_annex");
            model.addEquality(rangeVar, LinearExpr.newBuilder()
                    .addTerm(maxScore, 1).addTerm(minAnnexScore, -1).build());
            scoreRangeVars.add(rangeVar);
            addDeadbandExcess(model, rangeVar, GROUP_RANGE_DEADBAND, false,
                    "range_annex", deadbandExcessVars);
            LOGGER.info("スコア均等化(別館): " + annexScoreVars.size() + "名対象, range≦"
                    + GROUP_RANGE_DEADBAND + "点(超過ペナルティ)+range最小化");
        }

        // --- ③大浴場スタッフ: 本館通常minとの点数差制約 + 偏差同士の均等化 ---
        // 各自: スコア ≒ 本館min − reduction×10（±OFFSET_DEADBAND点、超過分ペナルティ）
        // 同士: 調整値（スコア + reduction×10）のrange ≦ BATH_DEV_RANGE_DEADBAND点
        //       （湯抜きあり/通常の混在時も「各自の目標からのズレ」が揃うことを保証する）
        {
            List<IntVar> bathAdjVars = new ArrayList<>();  // スコア + reduction×10（本館minと直接比較する調整値）
            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                String staffName = staffInfo.staff.name;
                if (staffInfo.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;

                NormalRoomDistributionDialog.StaffDistribution dist =
                        config.roomDistribution != null ? config.roomDistribution.get(staffName) : null;
                if (dist == null || dist.mainSingleAssignedRooms <= 0) continue;

                // baseScore = 通常室×10 + ツイン換算×10 + リネン庫×4
                int baseScore = dist.mainSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(dist.mainTwinAssignedRooms) * 10)
                        + staffInfo.linenClosetFloorCount * 4;
                IntVar scoreVar = buildEcoScoreVar(model, ecoVars, buildingData.mainFloors,
                        staffName, baseScore, "score_bath_" + staffName);
                int reductionPts = staffInfo.bathCleaningType.reduction * 10;
                IntVar adjVar = model.newIntVar(0, 20000, "adj_bath_" + staffName);
                model.addEquality(adjVar, LinearExpr.newBuilder()
                        .addTerm(scoreVar, 1).add(reductionPts).build());
                bathAdjVars.add(adjVar);

                if (minMainScore != null) {
                    // dev = スコア − (本館min − reduction×10) = adj − 本館min
                    IntVar devVar = model.newIntVar(-20000, 20000, "dev_bath_" + staffName);
                    model.addEquality(devVar, LinearExpr.newBuilder()
                            .addTerm(adjVar, 1).addTerm(minMainScore, -1).build());
                    addDeadbandExcess(model, devVar, OFFSET_DEADBAND, true,
                            "dev_bath_" + staffName, deadbandExcessVars);
                }
                LOGGER.info(String.format("点数差制約(大浴場): %s baseScore=%d 目標=本館min−%d±%d点",
                        staffName, baseScore, reductionPts, OFFSET_DEADBAND));
            }
            if (minMainScore == null && !bathAdjVars.isEmpty()) {
                LOGGER.info("点数差制約(大浴場): 本館通常スタッフ不在のため基準オフセット制約はスキップ");
            }
            if (bathAdjVars.size() >= 2) {
                IntVar minAdj = model.newIntVar(0, 20000, "min_adj_bath");
                IntVar maxAdj = model.newIntVar(0, 20000, "max_adj_bath");
                model.addMinEquality(minAdj, bathAdjVars.toArray(new IntVar[0]));
                model.addMaxEquality(maxAdj, bathAdjVars.toArray(new IntVar[0]));
                IntVar rangeVar = model.newIntVar(0, 20000, "range_bath");
                model.addEquality(rangeVar, LinearExpr.newBuilder()
                        .addTerm(maxAdj, 1).addTerm(minAdj, -1).build());
                scoreRangeVars.add(rangeVar);
                addDeadbandExcess(model, rangeVar, BATH_DEV_RANGE_DEADBAND, false,
                        "range_bath", deadbandExcessVars);
                LOGGER.info("点数差制約(大浴場): " + bathAdjVars.size() + "名対象, 偏差range≦"
                        + BATH_DEV_RANGE_DEADBAND + "点(超過ペナルティ)+range最小化");
            }
        }

        // --- ④備品発注スタッフ: 所属建物の通常minとの点数差制約（−60点±8点） ---
        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;
            if (!staffInfo.isSuppliesOrder) continue;
            if (staffInfo.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;

            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ? config.roomDistribution.get(staffName) : null;
            if (dist == null) continue;
            // 所属建物の判定はフィルタ前のoriginalConfigベースで行う
            NormalRoomDistributionDialog.StaffDistribution sideDist =
                    (origDistMap != null && origDistMap.get(staffName) != null)
                            ? origDistMap.get(staffName) : dist;
            int mainRooms = sideDist.mainSingleAssignedRooms + sideDist.mainTwinAssignedRooms;
            int annexRooms = sideDist.annexSingleAssignedRooms + sideDist.annexTwinAssignedRooms;
            boolean isMainSide = mainRooms > 0 && annexRooms == 0;
            boolean isAnnexSide = annexRooms > 0 && mainRooms == 0;
            IntVar minRef = isMainSide ? minMainScore : (isAnnexSide ? minAnnexScore : null);
            if (minRef == null) {
                LOGGER.info("点数差制約(備品発注): " + staffName + " 基準グループ不在または両建物担当のためスキップ");
                continue;
            }

            int baseScore;
            IntVar scoreVar;
            if (isMainSide) {
                baseScore = dist.mainSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(dist.mainTwinAssignedRooms) * 10)
                        + staffInfo.linenClosetFloorCount * 4;
                scoreVar = buildEcoScoreVar(model, ecoVars, buildingData.mainFloors,
                        staffName, baseScore, "score_sup_" + staffName);
            } else {
                baseScore = dist.annexSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(dist.annexTwinAssignedRooms) * 10);
                scoreVar = buildEcoScoreVar(model, ecoVars, buildingData.annexFloors,
                        staffName, baseScore, "score_sup_" + staffName);
            }
            int offsetPts = AdaptiveRoomOptimizer.SUPPLIES_ORDER_REDUCTION * 10;
            // dev = スコア − (所属建物min − 60)
            IntVar devVar = model.newIntVar(-20000, 20000, "dev_sup_" + staffName);
            model.addEquality(devVar, LinearExpr.newBuilder()
                    .addTerm(scoreVar, 1).addTerm(minRef, -1).add(offsetPts).build());
            addDeadbandExcess(model, devVar, OFFSET_DEADBAND, true,
                    "dev_sup_" + staffName, deadbandExcessVars);
            LOGGER.info(String.format("点数差制約(備品発注): %s baseScore=%d 目標=%smin−%d±%d点",
                    staffName, baseScore, isMainSide ? "本館" : "別館", offsetPts, OFFSET_DEADBAND));
        }

        // --- ⑤館またぎスタッフ: 総スコア（本館+別館）の点数差制約 ---
        // 本館と別館は別モデルで解かれるため「別館minスコア」を変数として参照できない。
        // 代わりにoriginalConfigから別館専任通常スタッフの基本スコア最小値（定数）を求め、
        // ECO見込み補正（+4点 ≒ 別館ECO約2室分）を加えた推定基準を使う。
        // 目標 = (別館基本min + 補正) − 10点、±OFFSET_DEADBAND点。
        // またぎのECO担当は片建物に限定される（determineCrossBuildingEcoSide）ため、
        // この制約はECO担当側のモデルでのみ実質的に効く（反対側モデルではスコアが定数となり無害）。
        {
            final int ANNEX_ECO_ADJ = 4;  // 別館通常スタッフに乗る見込みECOの換算補正
            // 別館専任の通常スタッフ（制限なし・非大浴・非備品）の基本スコア最小値（②と同式・ECO除く）
            int annexBaseMin = Integer.MAX_VALUE;
            if (originalConfig != null && originalConfig.extendedStaffInfo != null
                    && originalConfig.roomDistribution != null) {
                for (AdaptiveRoomOptimizer.ExtendedStaffInfo oInfo : originalConfig.extendedStaffInfo) {
                    String oName = oInfo.staff.name;
                    if (oInfo.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
                    if (oInfo.isSuppliesOrder) continue;
                    AdaptiveRoomOptimizer.PointConstraint oPc =
                            originalConfig.pointConstraints != null ? originalConfig.pointConstraints.get(oName) : null;
                    if (oPc != null && !"制限なし".equals(oPc.constraintType)) continue;
                    NormalRoomDistributionDialog.StaffDistribution od = originalConfig.roomDistribution.get(oName);
                    if (od == null) continue;
                    int oMain = od.mainSingleAssignedRooms + od.mainTwinAssignedRooms;
                    int oAnnex = od.annexSingleAssignedRooms + od.annexTwinAssignedRooms;
                    if (oMain > 0 || oAnnex == 0) continue;  // 別館専任のみ
                    int base = od.annexSingleAssignedRooms * 10
                            + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(od.annexTwinAssignedRooms) * 10);
                    annexBaseMin = Math.min(annexBaseMin, base);
                }
            }

            for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
                String staffName = staffInfo.staff.name;
                if (staffInfo.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
                if (staffInfo.isSuppliesOrder) continue;
                AdaptiveRoomOptimizer.PointConstraint pc = config.pointConstraints.get(staffName);
                if (pc != null && !"制限なし".equals(pc.constraintType)) continue;

                NormalRoomDistributionDialog.StaffDistribution origDist =
                        origDistMap != null ? origDistMap.get(staffName) : null;
                if (origDist == null) continue;
                int mainRooms = origDist.mainSingleAssignedRooms + origDist.mainTwinAssignedRooms;
                int annexRooms = origDist.annexSingleAssignedRooms + origDist.annexTwinAssignedRooms;
                if (mainRooms <= 0 || annexRooms <= 0) continue;  // 両建物担当のみ対象

                if (annexBaseMin == Integer.MAX_VALUE) {
                    LOGGER.info("点数差制約(館またぎ): " + staffName + " 別館専任通常スタッフ不在のためスキップ");
                    continue;
                }

                // baseScore = 本館分 + 別館分（フィルタ前の全体値、リネン庫込み）
                int baseScore = origDist.mainSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(origDist.mainTwinAssignedRooms) * 10)
                        + origDist.annexSingleAssignedRooms * 10
                        + (int)(AdaptiveRoomOptimizer.calculateTwinConversion(origDist.annexTwinAssignedRooms) * 10)
                        + staffInfo.linenClosetFloorCount * 4;
                // ECO変数はこのモデルに存在する建物分のみ（担当禁止側は0のため合計スコアとして正しい）
                List<AdaptiveRoomOptimizer.FloorInfo> splitAllFloors = new ArrayList<>(buildingData.mainFloors);
                splitAllFloors.addAll(buildingData.annexFloors);
                IntVar scoreVar = buildEcoScoreVar(model, ecoVars, splitAllFloors,
                        staffName, baseScore, "score_split_" + staffName);
                int targetConst = annexBaseMin + ANNEX_ECO_ADJ - 10;
                // dev = 総スコア − 推定目標
                IntVar devVar = model.newIntVar(-20000, 20000, "dev_split_" + staffName);
                model.addEquality(devVar, LinearExpr.newBuilder()
                        .addTerm(scoreVar, 1).add(-targetConst).build());
                addDeadbandExcess(model, devVar, OFFSET_DEADBAND, true,
                        "dev_split_" + staffName, deadbandExcessVars);
                LOGGER.info(String.format("点数差制約(館またぎ): %s baseScore=%d 目標=%d点(推定別館min%d+%d−10)±%d点",
                        staffName, baseScore, targetConst, annexBaseMin, ANNEX_ECO_ADJ, OFFSET_DEADBAND));
            }
        }

        // === 目的関数: シングル優先（重み1000）+ ECO未割当（重み100）+ 許容幅超過（重み30/点）
        //     + ★リネン庫階の通常清掃優先（重み20）+ 大浴2フロア目ペナルティ（重み10）
        //     + ★★ツイン回避（重み5）+ スコア均等化（重み1） ===
        // 優先順位: 通常室全室埋める > ECO全室埋める > 点数差の許容幅内維持 > リネン庫階の通常清掃優先
        //           > 大浴1フロア維持 > ツイン回避 > スコア均等化
        LinearExprBuilder objectiveBuilder = LinearExpr.newBuilder();
        boolean hasObjective = false;
        for (IntVar sv : shortageVars) {
            objectiveBuilder.addTerm(sv, 1000);
            hasObjective = true;
        }
        for (BoolVar bv : bathSecondFloorVars) {
            objectiveBuilder.addTerm(bv, 10);
            hasObjective = true;
        }
        for (IntVar ev : ecoShortageVars) {
            objectiveBuilder.addTerm(ev, 100);  // 1→100: ECO全室埋めをスコア均等化より優先
            hasObjective = true;
        }
        for (IntVar xv : excludedTypeVars) {
            // ★除外タイプ: 1室あたり重み90（ECO全室埋め(100)より弱く、点数差の許容幅維持(30/点)より強い）
            objectiveBuilder.addTerm(xv, EXCLUDED_TYPE_WEIGHT);
            hasObjective = true;
        }
        for (IntVar dv : deadbandExcessVars) {
            // 許容幅超過ペナルティ（ECO全室埋めより弱く、大浴2フロア回避より強い
            // → 許容幅を超えるくらいなら2フロア目のECOを取りに行く）
            objectiveBuilder.addTerm(dv, DEADBAND_EXCESS_WEIGHT);
            hasObjective = true;
        }
        for (BoolVar lv : linenEcoOnlyVars) {
            // ★通常清掃優先: ECOのみの階をリネン庫階にしない（許容幅超過より弱く、大浴1フロア維持より強い）
            objectiveBuilder.addTerm(lv, 20);
            hasObjective = true;
        }
        for (BoolVar tv : linenBathTwinFloorVars) {
            objectiveBuilder.addTerm(tv, 5);    // ★★ツイン回避（大浴1フロア維持より弱く、均等化より強い）
            hasObjective = true;
        }
        for (IntVar rv : scoreRangeVars) {
            objectiveBuilder.addTerm(rv, 1);    // スコアrange最小化（ECO埋めより低優先）
            hasObjective = true;
        }
        if (hasObjective) {
            model.minimize(objectiveBuilder.build());
        }

        // === イテレーティブ解探索（nogoodループ） ===
        List<PartialSolutionResult> results = new ArrayList<>();
        int maxIterations = maxSolutions + 10;  // 部分解も見つかるため余裕を持つ
        int consecutivePartial = 0;  // ★早期打ち切り: 連続部分解カウンタ（FEASIBLE時間切れ対策）

        for (int iteration = 0; iteration < maxIterations; iteration++) {
            CpSolver solver = new CpSolver();
            solver.getParameters().setMaxTimeInSeconds(5.0);

            CpSolverStatus status = solver.solve(model);

            if (status != CpSolverStatus.OPTIMAL && status != CpSolverStatus.FEASIBLE) {
                LOGGER.info(String.format("統合割り振り: イテレーション%dで解なし（ステータス=%s）、探索終了",
                        iteration + 1, status));
                break;
            }

            // shortage計算（シングル）
            int totalShortage = 0;
            for (IntVar shortageVar : shortageVars) {
                totalShortage += (int) solver.value(shortageVar);
            }

            // shortage計算（ECO）
            int totalEcoShortage = 0;
            for (IntVar ecoShortVar : ecoShortageVars) {
                totalEcoShortage += (int) solver.value(ecoShortVar);
            }

            // ソリューション構築（ECO含む）
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments =
                    buildSolutionFromSolver(solver, xVars, twinVars, ecoVars, staffList, buildingData, config);

            int totalAssigned = 0, totalTarget = 0;
            Map<String, Integer> staffShortage = new HashMap<>();
            List<String> shortageDetails = new ArrayList<>();  // ★不足箇所表示: 詳細ログ行

            for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                String sn = si.staff.name;
                NormalRoomDistributionDialog.StaffDistribution d =
                        config.roomDistribution != null ?
                                config.roomDistribution.get(sn) : null;
                if (d == null) continue;

                int target = d.mainSingleAssignedRooms + d.annexSingleAssignedRooms;
                totalTarget += target;

                int mainShort = 0, annexShort = 0;
                if (staffShortageVars.containsKey(sn + "_main")) {
                    mainShort = (int) solver.value(staffShortageVars.get(sn + "_main"));
                }
                if (staffShortageVars.containsKey(sn + "_annex")) {
                    annexShort = (int) solver.value(staffShortageVars.get(sn + "_annex"));
                }

                int assigned = target - mainShort - annexShort;
                totalAssigned += assigned;
                staffShortage.put(sn, mainShort + annexShort);

                // ★不足箇所表示: 不足のあるスタッフの詳細行（建物別内訳＋担当階）を組み立てる
                if (mainShort + annexShort > 0) {
                    String floorsText = "不明";
                    for (AdaptiveRoomOptimizer.StaffAssignment a : assignments) {
                        if (a.staff.name.equals(sn)) {
                            List<Integer> floors = new ArrayList<>(a.floors);
                            Collections.sort(floors);
                            StringBuilder fb = new StringBuilder();
                            for (int f : floors) {
                                if (fb.length() > 0) fb.append(",");
                                fb.append(f).append("階");
                            }
                            if (fb.length() > 0) floorsText = fb.toString();
                            break;
                        }
                    }
                    StringBuilder detail = new StringBuilder();
                    if (mainShort > 0)  detail.append("本館").append(mainShort).append("室");
                    if (annexShort > 0) {
                        if (detail.length() > 0) detail.append("、");
                        detail.append("別館").append(annexShort).append("室");
                    }
                    shortageDetails.add(String.format("  └ シングル不足: %s %s（担当階: %s）",
                            sn, detail, floorsText));
                }
            }

            // ★不足箇所表示: ECO不足の階→不足室数を収集
            Map<Integer, Integer> ecoShortageByFloor = new LinkedHashMap<>();
            for (Map.Entry<Integer, IntVar> entry : floorEcoShortByFloor.entrySet()) {
                int v = (int) solver.value(entry.getValue());
                if (v > 0) ecoShortageByFloor.put(entry.getKey(), v);
            }

            results.add(new PartialSolutionResult(assignments, totalAssigned, totalTarget, staffShortage, totalEcoShortage, ecoShortageByFloor));
            LOGGER.info(String.format("統合割り振り: イテレーション%d - %s（シングルshortage=%d, ECO shortage=%d）",
                    iteration + 1,
                    (totalShortage == 0 && totalEcoShortage == 0) ? "完全解" : "部分解",
                    totalShortage, totalEcoShortage));

            // ★不足箇所表示: 部分解の場合はどこで不足しているかを表示
            for (String detail : shortageDetails) {
                LOGGER.info(detail);
            }
            for (Map.Entry<Integer, Integer> entry : ecoShortageByFloor.entrySet()) {
                LOGGER.info(String.format("  └ ECO不足: %d階 %d室", entry.getKey(), entry.getValue()));
            }

            // 完全解の数をカウント（シングル+ECO両方0）
            long completeCount = results.stream().filter(r -> r.shortage == 0 && r.ecoShortage == 0).count();
            boolean isPartial = (totalShortage > 0 || totalEcoShortage > 0);

            // ★早期打ち切り(a): OPTIMALでシングル不足が出た場合、この制約下ではshortage=0の解が
            // 存在しないことが実質確定している（シングル不足の重み1000は他の目的関数項より支配的）。
            // 以降のnogood探索は無駄なため打ち切り、次の緩和ステップへ進む。
            if (status == CpSolverStatus.OPTIMAL && totalShortage > 0) {
                LOGGER.info("統合割り振り: この制約下では完全解が存在しないため探索を打ち切ります（次の緩和ステップへ）");
                break;
            }

            // ★早期打ち切り(b): 完全解を1個以上確保済みで部分解が出始めた場合、
            // 残りイテレーションも部分解で埋まる見込みが高いため多様性収集を終了する。
            if (isPartial && completeCount >= 1) {
                LOGGER.info(String.format(
                        "統合割り振り: 完全解%d個を確保済みのため、部分解が出た時点で探索を終了します", completeCount));
                break;
            }

            // ★早期打ち切り(c): 部分解が連続した場合（FEASIBLE時間切れでOPTIMAL証明が取れない日を含む）、
            // nogoodループは解の多様性を集める仕組みであり完全解の発見可能性を上げるものではないため、
            // 完全解の見込み薄と判断して次の緩和ステップへ進む。部分解はresultsに残るので
            // 全ステップ失敗時の最良部分解フォールバックは従来どおり機能する。
            if (isPartial) {
                consecutivePartial++;
                if (consecutivePartial >= 2) {
                    LOGGER.info("統合割り振り: 部分解が連続したため探索を打ち切ります（次の緩和ステップへ）");
                    break;
                }
            } else {
                consecutivePartial = 0;
            }

            if (completeCount >= maxSolutions) {
                LOGGER.info(String.format("統合割り振り: 目標の%d個の完全解を取得、探索終了", maxSolutions));
                break;
            }

            // === Nogood制約追加: このy変数パターンを禁止 ===
            // 「少なくとも1つのy変数が今回と異なる値を取る」ことを強制
            List<Literal> nogoodLiterals = new ArrayList<>();
            for (Map.Entry<String, BoolVar> entry : yVars.entrySet()) {
                BoolVar y = entry.getValue();
                if (solver.value(y) == 1) {
                    nogoodLiterals.add(y.not());  // 今回1だったものが0になる可能性
                } else {
                    nogoodLiterals.add(y);          // 今回0だったものが1になる可能性
                }
            }
            if (!nogoodLiterals.isEmpty()) {
                model.addBoolOr(nogoodLiterals.toArray(new Literal[0]));
            }
        }

        if (results.isEmpty()) {
            LOGGER.warning("統合割り振りで解が見つかりませんでした");
        } else {
            long completeCount = results.stream().filter(r -> r.shortage == 0 && r.ecoShortage == 0).count();
            long singlesOnlyCount = results.stream().filter(r -> r.shortage == 0 && r.ecoShortage > 0).count();
            LOGGER.info(String.format("統合割り振り: 合計%d個の解（完全解%d個、シングルのみ完全%d個、部分解%d個）",
                    results.size(), completeCount, singlesOnlyCount,
                    results.size() - completeCount - singlesOnlyCount));
        }

        return results;
    }

    /**
     * ★★必須清掃: フロア別必要数のハード制約をモデルへ追加する。
     *
     * ・本館フロア: 全通常清掃タイプの合計 ≥ 必要数
     *   （本館ツイン統合により本館はタイプ区別なし・全て x 変数のため、合計で下限を課す。
     *     部屋番号確定は RoomNumberAssigner が必須部屋を優先取得するため、
     *     フロア合計さえ確保できれば必須部屋は必ず割り当てられる）
     * ・別館フロア: 正規化タイプ別に Σx ≥ 必要数、ツインは Σt ≥ 必要数
     *   （RoomNumberAssigner の別館割り当てはタイプ別に厳密なため、タイプ別に下限を課す）
     *
     * 防御的処理:
     * ・必要数はフロア供給数でキャップする（通常はダイアログのバリデーション済みだが、
     *   データ不整合時に解なし連鎖となるのを防ぐ）
     * ・該当フロアの変数が存在しない場合（その建物に割り振りスタッフがいない等）は
     *   制約を適用できないため警告ログのみ（解なしにしない）
     *
     * 本館・別館は分離最適化されるが、buildingData に含まれるフロアのみを走査するため
     * 本館モデルでは本館分のみ・別館モデルでは別館分のみが自然に適用される。
     */
    private static void addRequiredCleaningConstraints(
            CpModel model,
            AdaptiveRoomOptimizer.BuildingData buildingData,
            List<AdaptiveRoomOptimizer.ExtendedStaffInfo> staffList,
            Map<String, IntVar> xVars,
            Map<String, IntVar> twinVars) {

        // --- 本館: タイプ区別なしの合計下限 ---
        if (requiredMainNormalByFloor != null) {
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                Integer req = requiredMainNormalByFloor.get(floor.floorNumber);
                if (req == null || req <= 0) continue;

                int supply = floor.roomCounts.values().stream().mapToInt(Integer::intValue).sum();
                int bound = Math.min(req, supply);
                if (bound <= 0) continue;
                if (bound < req) {
                    LOGGER.warning(String.format(
                            "必須清掃制約: 本館%dF の必要数%d室が供給%d室を超えるため%d室に調整しました",
                            floor.floorNumber, req, supply, bound));
                }

                List<IntVar> vars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                    for (String rt : floor.roomCounts.keySet()) {
                        String vn = String.format("x_%s_%d_%s", si.staff.name, floor.floorNumber, rt);
                        if (xVars.containsKey(vn)) vars.add(xVars.get(vn));
                    }
                    // 本館ツイン統合により本館の t 変数は通常存在しないが、念のため加算対象に含める
                    String tvn = String.format("t_%s_%d", si.staff.name, floor.floorNumber);
                    if (twinVars.containsKey(tvn)) vars.add(twinVars.get(tvn));
                }
                if (vars.isEmpty()) {
                    LOGGER.warning(String.format(
                            "必須清掃制約: 本館%dF に割り当て可能な変数がないため制約を適用できません（必要数%d室）",
                            floor.floorNumber, bound));
                    continue;
                }
                model.addGreaterOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), bound);
                LOGGER.info(String.format("必須清掃制約: 本館%dF 通常清掃 ≥ %d室（ハード）",
                        floor.floorNumber, bound));
            }
        }

        // --- 別館: タイプ別下限（シングル等） ---
        if (requiredAnnexSinglesByFloorType != null) {
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                Map<String, Integer> reqByType = requiredAnnexSinglesByFloorType.get(floor.floorNumber);
                if (reqByType == null || reqByType.isEmpty()) continue;

                for (Map.Entry<String, Integer> en : reqByType.entrySet()) {
                    String roomType = en.getKey();
                    int req = en.getValue();
                    if (req <= 0) continue;
                    if (isAnnexTwin(roomType)) continue;  // ツインは下のツイン制約が担当（防御）

                    int supply = floor.roomCounts.getOrDefault(roomType, 0);
                    int bound = Math.min(req, supply);
                    if (bound <= 0) continue;
                    if (bound < req) {
                        LOGGER.warning(String.format(
                                "必須清掃制約: 別館%dF %s の必要数%d室が供給%d室を超えるため%d室に調整しました",
                                floor.floorNumber - 20, roomType, req, supply, bound));
                    }

                    List<IntVar> vars = new ArrayList<>();
                    for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                        String vn = String.format("x_%s_%d_%s", si.staff.name, floor.floorNumber, roomType);
                        if (xVars.containsKey(vn)) vars.add(xVars.get(vn));
                    }
                    if (vars.isEmpty()) {
                        LOGGER.warning(String.format(
                                "必須清掃制約: 別館%dF %s に割り当て可能な変数がないため制約を適用できません（必要数%d室）",
                                floor.floorNumber - 20, roomType, bound));
                        continue;
                    }
                    model.addGreaterOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), bound);
                    LOGGER.info(String.format("必須清掃制約: 別館%dF %s ≥ %d室（ハード）",
                            floor.floorNumber - 20, roomType, bound));
                }
            }
        }

        // --- 別館: ツイン下限 ---
        if (requiredAnnexTwinsByFloor != null) {
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                Integer req = requiredAnnexTwinsByFloor.get(floor.floorNumber);
                if (req == null || req <= 0) continue;

                int twinSupply = floor.roomCounts.entrySet().stream()
                        .filter(e -> isAnnexTwin(e.getKey()))
                        .mapToInt(Map.Entry::getValue).sum();
                int bound = Math.min(req, twinSupply);
                if (bound <= 0) continue;
                if (bound < req) {
                    LOGGER.warning(String.format(
                            "必須清掃制約: 別館%dF ツインの必要数%d室が供給%d室を超えるため%d室に調整しました",
                            floor.floorNumber - 20, req, twinSupply, bound));
                }

                List<IntVar> vars = new ArrayList<>();
                for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : staffList) {
                    String tvn = String.format("t_%s_%d", si.staff.name, floor.floorNumber);
                    if (twinVars.containsKey(tvn)) vars.add(twinVars.get(tvn));
                }
                if (vars.isEmpty()) {
                    LOGGER.warning(String.format(
                            "必須清掃制約: 別館%dF ツインに割り当て可能な変数がないため制約を適用できません（必要数%d室）",
                            floor.floorNumber - 20, bound));
                    continue;
                }
                model.addGreaterOrEqual(LinearExpr.sum(vars.toArray(new IntVar[0])), bound);
                LOGGER.info(String.format("必須清掃制約: 別館%dF ツイン ≥ %d室（ハード）",
                        floor.floorNumber - 20, bound));
            }
        }
    }

    /**
     * CpSolverからソリューションを構築（ECO含む）
     */
    private static List<AdaptiveRoomOptimizer.StaffAssignment> buildSolutionFromSolver(
            CpSolver solver,
            Map<String, IntVar> xVars,
            Map<String, IntVar> twinVars,
            Map<String, IntVar> ecoVars,
            List<AdaptiveRoomOptimizer.ExtendedStaffInfo> staffList,
            AdaptiveRoomOptimizer.BuildingData buildingData,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        List<AdaptiveRoomOptimizer.StaffAssignment> result = new ArrayList<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo staffInfo : staffList) {
            String staffName = staffInfo.staff.name;

            Map<Integer, AdaptiveRoomOptimizer.RoomAllocation> mainAssignments = new TreeMap<>();
            Map<Integer, AdaptiveRoomOptimizer.RoomAllocation> annexAssignments = new TreeMap<>();

            // 本館
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
                Map<String, Integer> rooms = new HashMap<>();
                // ツイン
                String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                if (twinVars.containsKey(tVarName)) {
                    int v = (int) solver.value(twinVars.get(tVarName));
                    if (v > 0) rooms.put("T", v);
                }
                // シングル
                for (String rt : floor.roomCounts.keySet()) {
                    if (isMainTwin(rt)) continue;
                    String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                    if (xVars.containsKey(vn)) {
                        int v = (int) solver.value(xVars.get(vn));
                        if (v > 0) rooms.put(rt, v);
                    }
                }
                // ECO
                int ecoCount = 0;
                String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) {
                    ecoCount = (int) solver.value(ecoVars.get(eVarName));
                }
                if (!rooms.isEmpty() || ecoCount > 0) {
                    mainAssignments.put(floor.floorNumber,
                            new AdaptiveRoomOptimizer.RoomAllocation(rooms, ecoCount));
                }
            }

            // 別館
            for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.annexFloors) {
                Map<String, Integer> rooms = new HashMap<>();
                // ツイン
                String tVarName = String.format("t_%s_%d", staffName, floor.floorNumber);
                if (twinVars.containsKey(tVarName)) {
                    int v = (int) solver.value(twinVars.get(tVarName));
                    if (v > 0) rooms.put("T", v);
                }
                // シングル
                for (String rt : floor.roomCounts.keySet()) {
                    if (isAnnexTwin(rt)) continue;
                    String vn = String.format("x_%s_%d_%s", staffName, floor.floorNumber, rt);
                    if (xVars.containsKey(vn)) {
                        int v = (int) solver.value(xVars.get(vn));
                        if (v > 0) rooms.put(rt, v);
                    }
                }
                // ECO
                int ecoCount = 0;
                String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
                if (ecoVars.containsKey(eVarName)) {
                    ecoCount = (int) solver.value(ecoVars.get(eVarName));
                }
                if (!rooms.isEmpty() || ecoCount > 0) {
                    annexAssignments.put(floor.floorNumber,
                            new AdaptiveRoomOptimizer.RoomAllocation(rooms, ecoCount));
                }
            }

            result.add(new AdaptiveRoomOptimizer.StaffAssignment(
                    staffInfo.staff, mainAssignments, annexAssignments, staffInfo.bathCleaningType, staffInfo.isLinenClosetCleaning, staffInfo.linenClosetFloorCount, staffInfo.isSuppliesOrder));
        }

        return result;
    }

    /**
     * 本館・別館分離用ヘルパー: 本館のみのBuildingDataを生成
     */
    private static AdaptiveRoomOptimizer.BuildingData buildingDataMainOnly(
            AdaptiveRoomOptimizer.BuildingData data) {
        int mainCount = data.mainFloors.stream()
                .mapToInt(AdaptiveRoomOptimizer.FloorInfo::getTotalNormalRooms).sum();
        return new AdaptiveRoomOptimizer.BuildingData(
                data.mainFloors, new ArrayList<>(), mainCount, 0);
    }

    /**
     * 本館・別館分離用ヘルパー: 別館のみのBuildingDataを生成
     */
    private static AdaptiveRoomOptimizer.BuildingData buildingDataAnnexOnly(
            AdaptiveRoomOptimizer.BuildingData data) {
        int annexCount = data.annexFloors.stream()
                .mapToInt(AdaptiveRoomOptimizer.FloorInfo::getTotalNormalRooms).sum();
        return new AdaptiveRoomOptimizer.BuildingData(
                new ArrayList<>(), data.annexFloors, 0, annexCount);
    }

    /**
     * 本館・別館分離用ヘルパー: 本館部屋を持つスタッフだけを含むconfigを生成
     * 各スタッフの別館フィールドは0にセット
     */
    private static AdaptiveRoomOptimizer.AdaptiveLoadConfig splitConfigForMain(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        List<FileProcessor.Staff> staffList = new ArrayList<>();
        List<AdaptiveRoomOptimizer.ExtendedStaffInfo> extList = new ArrayList<>();
        Map<String, AdaptiveRoomOptimizer.BathCleaningType> bathMap = new HashMap<>();
        Map<String, NormalRoomDistributionDialog.StaffDistribution> distMap = new HashMap<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            String name = info.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ? config.roomDistribution.get(name) : null;
            if (dist == null) continue;

            // ★修正: ECO事前割り当てではなく通常室のみで本館担当かを判定
            int mainTotal = dist.mainSingleAssignedRooms + dist.mainTwinAssignedRooms;
            if (mainTotal == 0) continue; // 本館通常室なし → スキップ

            staffList.add(info.staff);
            extList.add(info);
            bathMap.put(name, info.bathCleaningType);

            // 別館フィールドをゼロにしたコピーを作成
            NormalRoomDistributionDialog.StaffDistribution mainDist =
                    new NormalRoomDistributionDialog.StaffDistribution(dist);
            mainDist.annexSingleAssignedRooms = 0;
            mainDist.annexTwinAssignedRooms = 0;
            mainDist.annexEcoAssignedRooms = 0;
            mainDist.annexAssignedRooms = 0;
            mainDist.assignedRooms = mainDist.mainAssignedRooms;
            distMap.put(name, mainDist);
        }

        return new AdaptiveRoomOptimizer.AdaptiveLoadConfig(
                staffList, extList, bathMap, config.pointConstraints, distMap);
    }

    /**
     * 本館・別館分離用ヘルパー: 別館部屋を持つスタッフだけを含むconfigを生成
     * 各スタッフの本館フィールドは0にセット
     */
    private static AdaptiveRoomOptimizer.AdaptiveLoadConfig splitConfigForAnnex(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        List<FileProcessor.Staff> staffList = new ArrayList<>();
        List<AdaptiveRoomOptimizer.ExtendedStaffInfo> extList = new ArrayList<>();
        Map<String, AdaptiveRoomOptimizer.BathCleaningType> bathMap = new HashMap<>();
        Map<String, NormalRoomDistributionDialog.StaffDistribution> distMap = new HashMap<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            String name = info.staff.name;
            NormalRoomDistributionDialog.StaffDistribution dist =
                    config.roomDistribution != null ? config.roomDistribution.get(name) : null;
            if (dist == null) continue;

            // ★修正: ECO事前割り当てではなく通常室のみで別館担当かを判定
            int annexTotal = dist.annexSingleAssignedRooms + dist.annexTwinAssignedRooms;
            if (annexTotal == 0) continue; // 別館通常室なし → スキップ

            staffList.add(info.staff);
            extList.add(info);
            bathMap.put(name, info.bathCleaningType);

            // 本館フィールドをゼロにしたコピーを作成
            NormalRoomDistributionDialog.StaffDistribution annexDist =
                    new NormalRoomDistributionDialog.StaffDistribution(dist);
            annexDist.mainSingleAssignedRooms = 0;
            annexDist.mainTwinAssignedRooms = 0;
            annexDist.mainEcoAssignedRooms = 0;
            annexDist.mainAssignedRooms = 0;
            annexDist.assignedRooms = annexDist.annexAssignedRooms;
            distMap.put(name, annexDist);
        }

        return new AdaptiveRoomOptimizer.AdaptiveLoadConfig(
                staffList, extList, bathMap, config.pointConstraints, distMap);
    }

    /**
     * スコア均等化・点数差制約用: baseScore + 対象フロアのECO×2 を表すスコア変数を構築する。
     * スコア = 通常室×10 + ツイン換算×10 + リネン庫×4 + ECO×2（呼び出し元がbaseScoreに前3項を詰める）
     */
    private static IntVar buildEcoScoreVar(CpModel model, Map<String, IntVar> ecoVars,
                                           List<AdaptiveRoomOptimizer.FloorInfo> floors,
                                           String staffName, int baseScore, String varName) {
        List<IntVar> ecoList = new ArrayList<>();
        int maxPossibleEco = 0;
        for (AdaptiveRoomOptimizer.FloorInfo floor : floors) {
            String eVarName = String.format("e_%s_%d", staffName, floor.floorNumber);
            if (ecoVars.containsKey(eVarName)) {
                ecoList.add(ecoVars.get(eVarName));
                maxPossibleEco += floor.ecoRooms;
            }
        }
        IntVar scoreVar = model.newIntVar(baseScore, baseScore + maxPossibleEco * 2L, varName);
        if (ecoList.isEmpty()) {
            model.addEquality(scoreVar, baseScore);
        } else {
            LinearExprBuilder eb = LinearExpr.newBuilder().add(baseScore);
            for (IntVar ev : ecoList) eb.addTerm(ev, 2);
            model.addEquality(scoreVar, eb.build());
        }
        return scoreVar;
    }

    /**
     * deadband付きソフト制約用: dev が許容幅 band を超えた分を表す変数を作り excessOut に追加する。
     * 幅内（|dev| ≦ band）なら超過変数は0になり無罰。目的関数側で超過変数に重みを掛けて最小化する。
     * @param twoSided true=両側（±band超過を計上）、false=正方向のみ（range変数など非負のdev用）
     */
    private static void addDeadbandExcess(CpModel model, IntVar dev, int band, boolean twoSided,
                                          String namePrefix, List<IntVar> excessOut) {
        IntVar over = model.newIntVar(0, 20000, namePrefix + "_over");
        // over ≧ dev − band（最小化により over = max(0, dev − band) に収束）
        model.addGreaterOrEqual(
                LinearExpr.newBuilder().addTerm(over, 1).addTerm(dev, -1).build(), -band);
        excessOut.add(over);
        if (twoSided) {
            IntVar under = model.newIntVar(0, 20000, namePrefix + "_under");
            // under ≧ −dev − band
            model.addGreaterOrEqual(
                    LinearExpr.newBuilder().addTerm(under, 1).addTerm(dev, 1).build(), -band);
            excessOut.add(under);
        }
    }

    /**
     * 本館結果と別館結果をマージ
     * 両建物に部屋があるスタッフは mainBuildingAssignments と annexBuildingAssignments を結合する
     */
    /**
     * 組み合わせのスコアばらつきを計算
     * 大浴清掃・本館通常清掃・別館通常清掃の3グループ内で
     * convertedTotalRooms の max-min を合計した値を返す（小さいほど均等）
     * 部屋数制限・業者制限スタッフは評価対象外
     */
    private static double calculateCombinationSpread(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {

        List<Double> bathScores   = new ArrayList<>();
        List<Double> mainScores   = new ArrayList<>();
        List<Double> annexScores  = new ArrayList<>();

        for (AdaptiveRoomOptimizer.StaffAssignment sa : assignments) {
            String name = sa.staff.name;

            // 部屋数制限・業者制限は除外
            AdaptiveRoomOptimizer.PointConstraint pc = config.pointConstraints.get(name);
            if (pc != null && !"制限なし".equals(pc.constraintType)) continue;

            double score = AdaptiveRoomOptimizer.calculateConvertedScore(sa);

            if (sa.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                bathScores.add(score);
            } else if (!sa.mainBuildingAssignments.isEmpty()) {
                mainScores.add(score);
            } else if (!sa.annexBuildingAssignments.isEmpty()) {
                annexScores.add(score);
            }
        }

        return groupSpread(bathScores) + groupSpread(mainScores) + groupSpread(annexScores);
    }

    /** グループ内のmax-min（1人以下なら0） */
    private static double groupSpread(List<Double> scores) {
        if (scores.size() < 2) return 0.0;
        double min = scores.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = scores.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        return max - min;
    }

    /**
     * ★★ツイン回避: 部屋タイプ（生データの型コード）が本館ツイン系（T/FD系）か判定する。
     * RoomNumberAssigner.mapRoomType の T/FD 判定と同一の型コードを対象とする。
     * ※isMainTwin(=常にfalse)は「モデル内で本館ツインをシングル等と区別しない」ための
     *   判定であり、本メソッドは実際のツイン型の有無を調べる用途（ペナルティ・ソート用）。
     */
    private static boolean isMainTwinRoomType(String roomType) {
        if (roomType == null) return false;
        switch (roomType.toUpperCase()) {
            case "T":
            case "NT":
            case "ANT":
            case "ADT":
            case "ZT":
            case "FD":
            case "NFD":
                return true;
            default:
                return false;
        }
    }

    /**
     * ★★ツイン回避: その日ツイン清掃（非ECO）がある本館フロアの階数集合を返す
     * （FloorInfo.roomCountsはECO除外済みの通常清掃部屋のみのため、そのまま判定できる）
     */
    private static Set<Integer> collectMainTwinFloors(
            AdaptiveRoomOptimizer.BuildingData buildingData) {
        Set<Integer> floors = new HashSet<>();
        for (AdaptiveRoomOptimizer.FloorInfo floor : buildingData.mainFloors) {
            int twinSupply = floor.roomCounts.entrySet().stream()
                    .filter(e -> isMainTwinRoomType(e.getKey()))
                    .mapToInt(Map.Entry::getValue).sum();
            if (twinSupply > 0) {
                floors.add(floor.floorNumber);
            }
        }
        return floors;
    }

    /**
     * ★★ツイン回避: リネン庫付き大浴清掃スタッフが「ツイン清掃あり本館フロア」で
     * 通常清掃部屋を1室以上持っている件数（違反数）を返す。0=完全回避。
     */
    private static int countLinenBathTwinFloorViolations(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Set<Integer> mainTwinFloors) {
        int violations = 0;
        for (AdaptiveRoomOptimizer.StaffAssignment sa : assignments) {
            if (sa.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;
            if (!sa.isLinenClosetCleaning || sa.linenClosetFloorCount <= 0) continue;
            for (Map.Entry<Integer, AdaptiveRoomOptimizer.RoomAllocation> e
                    : sa.mainBuildingAssignments.entrySet()) {
                if (!mainTwinFloors.contains(e.getKey())) continue;
                int normalRooms = e.getValue().roomCounts.values().stream()
                        .mapToInt(Integer::intValue).sum();
                if (normalRooms > 0) violations++;
            }
        }
        return violations;
    }

    private static List<AdaptiveRoomOptimizer.StaffAssignment> mergeMainAnnexAssignments(
            List<AdaptiveRoomOptimizer.StaffAssignment> mainList,
            List<AdaptiveRoomOptimizer.StaffAssignment> annexList,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig) {

        Map<String, AdaptiveRoomOptimizer.StaffAssignment> mainMap = new HashMap<>();
        for (AdaptiveRoomOptimizer.StaffAssignment sa : mainList) {
            mainMap.put(sa.staff.name, sa);
        }
        Map<String, AdaptiveRoomOptimizer.StaffAssignment> annexMap = new HashMap<>();
        for (AdaptiveRoomOptimizer.StaffAssignment sa : annexList) {
            annexMap.put(sa.staff.name, sa);
        }

        List<AdaptiveRoomOptimizer.StaffAssignment> result = new ArrayList<>();

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : originalConfig.extendedStaffInfo) {
            String name = info.staff.name;
            AdaptiveRoomOptimizer.StaffAssignment mainSa = mainMap.get(name);
            AdaptiveRoomOptimizer.StaffAssignment annexSa = annexMap.get(name);

            if (mainSa != null && annexSa != null) {
                // 両建物に部屋があるスタッフ: main側の本館割当 + annex側の別館割当を結合
                Map<Integer, AdaptiveRoomOptimizer.RoomAllocation> mergedMain =
                        new HashMap<>(mainSa.mainBuildingAssignments);
                Map<Integer, AdaptiveRoomOptimizer.RoomAllocation> mergedAnnex =
                        new HashMap<>(annexSa.annexBuildingAssignments);
                result.add(new AdaptiveRoomOptimizer.StaffAssignment(
                        info.staff, mergedMain, mergedAnnex,
                        info.bathCleaningType, info.isLinenClosetCleaning, info.linenClosetFloorCount,
                        info.isSuppliesOrder));
            } else if (mainSa != null) {
                result.add(mainSa);
            } else if (annexSa != null) {
                result.add(annexSa);
            } else {
                // 割当なし（空）
                result.add(new AdaptiveRoomOptimizer.StaffAssignment(
                        info.staff, new HashMap<>(), new HashMap<>(),
                        info.bathCleaningType, info.isLinenClosetCleaning, info.linenClosetFloorCount,
                        info.isSuppliesOrder));
            }
        }

        LOGGER.info("=== 本館・別館マージ結果 ===");
        for (AdaptiveRoomOptimizer.StaffAssignment sa : result) {
            LOGGER.info(String.format("  %s: %d室", sa.staff.name, sa.getTotalRooms()));
        }
        return result;
    }

    /**
     * ★追加: 跨ぎスタッフのECO担当建物を事前決定する
     * 本館・別館の合計ECO室数を比較し、ECO室数が多い建物をECO担当側とする。
     * 同数の場合は本館をECO担当側とする。
     * noMainEcoStaff: 本館でECO禁止（別館がECO担当）のスタッフ名セット
     * noAnnexEcoStaff: 別館でECO禁止（本館がECO担当）のスタッフ名セット
     */
    private static void determineCrossBuildingEcoSide(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            AdaptiveRoomOptimizer.BuildingData buildingData,
            Set<String> noMainEcoStaff,
            Set<String> noAnnexEcoStaff) {

        // 建物全体のECO室数合計
        int totalMainEco = buildingData.mainFloors.stream()
                .mapToInt(f -> f.ecoRooms).sum();
        int totalAnnexEco = buildingData.annexFloors.stream()
                .mapToInt(f -> f.ecoRooms).sum();

        Map<String, NormalRoomDistributionDialog.StaffDistribution> origDistMap =
                (originalConfig != null && originalConfig.roomDistribution != null)
                        ? originalConfig.roomDistribution
                        : (config.roomDistribution != null ? config.roomDistribution : null);
        if (origDistMap == null) return;

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            String name = info.staff.name;
            NormalRoomDistributionDialog.StaffDistribution origDist = origDistMap.get(name);
            if (origDist == null) continue;

            int mainR = origDist.mainSingleAssignedRooms + origDist.mainTwinAssignedRooms;
            int annexR = origDist.annexSingleAssignedRooms + origDist.annexTwinAssignedRooms;

            // 跨ぎスタッフ（両館に通常清掃あり）のみ対象
            if (mainR == 0 || annexR == 0) continue;

            if (totalMainEco >= totalAnnexEco) {
                // 本館のECO室が多い or 同数 → 本館をECO担当、別館はECO禁止
                noAnnexEcoStaff.add(name);
                LOGGER.info(String.format(
                        "跨ぎスタッフ %s: 本館ECO担当（本館ECO合計=%d >= 別館ECO合計=%d）、別館ECO禁止",
                        name, totalMainEco, totalAnnexEco));
            } else {
                // 別館のECO室が多い → 別館をECO担当、本館はECO禁止
                noMainEcoStaff.add(name);
                LOGGER.info(String.format(
                        "跨ぎスタッフ %s: 別館ECO担当（別館ECO合計=%d > 本館ECO合計=%d）、本館ECO禁止",
                        name, totalAnnexEco, totalMainEco));
            }
        }
    }

    /**
     * ★追加: 跨ぎスタッフのチェックアウト専用建物を事前決定する
     * 本館・別館の割り当て室数を比較し、室数が少ない方をチェックアウト（roomStatus=2）専用側とする。
     * 同数の場合は別館をチェックアウト専用側とする。
     * checkoutMainStaff: 本館がチェックアウト専用のスタッフ名セット
     * checkoutAnnexStaff: 別館がチェックアウト専用のスタッフ名セット
     */
    private static void determineCrossBuildingCheckoutSide(
            AdaptiveRoomOptimizer.AdaptiveLoadConfig config,
            AdaptiveRoomOptimizer.AdaptiveLoadConfig originalConfig,
            Set<String> checkoutMainStaff,
            Set<String> checkoutAnnexStaff) {

        Map<String, NormalRoomDistributionDialog.StaffDistribution> origDistMap =
                (originalConfig != null && originalConfig.roomDistribution != null)
                        ? originalConfig.roomDistribution
                        : (config.roomDistribution != null ? config.roomDistribution : null);
        if (origDistMap == null) return;

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo info : config.extendedStaffInfo) {
            String name = info.staff.name;
            NormalRoomDistributionDialog.StaffDistribution origDist = origDistMap.get(name);
            if (origDist == null) continue;

            int mainR = origDist.mainSingleAssignedRooms + origDist.mainTwinAssignedRooms;
            int annexR = origDist.annexSingleAssignedRooms + origDist.annexTwinAssignedRooms;

            // 跨ぎスタッフ（両館に通常清掃あり）のみ対象
            if (mainR == 0 || annexR == 0) continue;

            if (mainR <= annexR) {
                // 本館の割り当て室数が少ない or 同数 → 本館をチェックアウト専用
                checkoutMainStaff.add(name);
                LOGGER.info(String.format(
                        "跨ぎスタッフ %s: 本館チェックアウト専用（本館=%d室 ≤ 別館=%d室）",
                        name, mainR, annexR));
            } else {
                // 別館の割り当て室数が少ない → 別館をチェックアウト専用
                checkoutAnnexStaff.add(name);
                LOGGER.info(String.format(
                        "跨ぎスタッフ %s: 別館チェックアウト専用（別館=%d室 < 本館=%d室）",
                        name, annexR, mainR));
            }
        }
    }

    /**
     * ★追加: 割り当て結果の未割当ECO室数を計算する（最適化後の警告表示用）
     * 全フロアのECO供給合計 − 割り当て済みECO合計 を返す。
     */
    public static int countUnassignedEco(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            List<AdaptiveRoomOptimizer.FloorInfo> floors) {
        if (assignments == null || floors == null) return 0;
        int supply = 0;
        for (AdaptiveRoomOptimizer.FloorInfo floor : floors) {
            supply += floor.ecoRooms;
        }
        int assigned = 0;
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            for (AdaptiveRoomOptimizer.RoomAllocation alloc : assignment.roomsByFloor.values()) {
                assigned += alloc.ecoRooms;
            }
        }
        return Math.max(0, supply - assigned);
    }

    private static int getMaxFloors(String staffName, AdaptiveRoomOptimizer.AdaptiveLoadConfig config) {
        int maxFloors = 2;

        AdaptiveRoomOptimizer.PointConstraint constraint = config.pointConstraints.get(staffName);
        if (constraint != null) {
            String type = constraint.constraintType;
            if (type.contains("業者") || type.contains("リライアンス")) {
                maxFloors = 3;
            }
        }

        for (AdaptiveRoomOptimizer.ExtendedStaffInfo si : config.extendedStaffInfo) {
            if (si.staff.name.equals(staffName) &&
                    si.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) {
                return 1;
            }
        }

        // 本館・別館両方割り振りでも maxFloors = 2 のまま
        // （各建物で個別に1フロア制限がかかるため、合計2フロアとなる）
        // if (mainR > 0 && annexR > 0) maxFloors = 4; は削除

        return maxFloors;
    }
}