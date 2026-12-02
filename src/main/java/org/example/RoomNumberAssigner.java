package org.example;

import java.util.*;
import java.util.stream.Collectors;
import java.util.logging.Logger;

/**
 * 部屋番号自動割り当て機能
 * スタッフ割り当て結果に具体的な部屋番号を割り当てる
 *
 * ★修正: リネン庫担当フロアのみ部屋番号を大きい順に割り当て
 * （リネン庫担当でないフロアは通常の昇順を維持）
 * ★別館リネン庫: 別館のリネン庫は末尾09と10の間にあるため、別館のリネン庫担当フロアは
 *   09または10から取り始め、同じフロアの誰も端から端へ移動しない組み合わせを選ぶ
 *
 * ★★★本館ツイン統合:
 * - 本館フロアは部屋タイプ（S/T等）を区別せず、部屋番号順にそのまま割り当てる
 *   （本館ツインは各フロアの最大番号のため、リネン庫担当フロアでは降順ルールにより
 *    リネン庫担当が自然にツインを先頭で取得する）
 * - 割り当て後、本館ツインを2室以上持つスタッフを検出し、同一フロア内で
 *   ツイン⇔シングルの1対1交換を行い「1人1部屋まで」に正規化する
 *   （部屋数・担当階・エコ数は一切変化しないため、スタッフ間の均等性は保たれる）
 * - 交換相手がいない場合は2室を許容し、警告リスト（getTwinWarnings）へ記録する
 * - 別館は従来どおり部屋タイプ別に厳密に割り当てる（変更なし）
 */
public class RoomNumberAssigner {
    private static final Logger LOGGER = Logger.getLogger(RoomNumberAssigner.class.getName());

    private final FileProcessor.CleaningData cleaningData;

    // ★★★本館ツイン統合: 正規化しきれなかった場合の警告（呼び出し元がログ・画面表示に使用）
    private final List<String> twinWarnings = new ArrayList<>();

    // ★レイトアウト: 大浴場清掃スタッフから移せなかったレイトアウト部屋の警告
    private final List<String> lateOutWarnings = new ArrayList<>();

    // ★除外タイプ: 除外を守れず緩めて割り当てた場合の警告
    private final List<String> excludedTypeWarnings = new ArrayList<>();

    // ★除外タイプ: スタッフ名 → 割り振らない部屋タイプのキー集合（"本館:T" などの形式）
    private Map<String, Set<String>> excludedRoomTypes = new HashMap<>();

    // ★指定部屋: スタッフ名 → そのスタッフが必ず清掃する部屋（通常清掃・非ECO）
    private Map<String, List<FileProcessor.Room>> specifiedRooms = new HashMap<>();

    // ★指定部屋: 指定どおりに割り当てられなかった場合の警告
    private final List<String> specifiedRoomWarnings = new ArrayList<>();

    // ★未割り当て表示: 直近の assignDetailedRooms で未割り当てに残った部屋
    private final List<FileProcessor.Room> unassignedRooms = new ArrayList<>();

    // ★★必須清掃: 「必ず割り振る部屋」の部屋番号（AdaptiveRoomOptimizerの静的設定から取得）
    //   空 = 未設定（従来動作と完全に同一）。
    //   各フロア内でこれらの部屋を優先的に取得し、連泊救済の入れ替えでも未割り当てへ戻さない。
    private Set<String> requiredRooms = new HashSet<>();

    // ★別館リネン庫: 別館のリネン庫は末尾09と10の間にある。下2桁がこの値以下なら「小さい側」。
    private static final int ANNEX_LINEN_LOW_SIDE_MAX = 9;

    // ★別館リネン庫: リネン庫担当が別館フロアでどちら側から取ったか（キー: スタッフ名#階、true=09→01側）
    private final Map<String, Boolean> annexLinenLowSide = new HashMap<>();

    // ★別館リネン庫: リネン庫担当はリネン庫からこの室数以内（間に挟む部屋数）の部屋を必ず含める
    private static final int ANNEX_LINEN_MAX_DISTANCE = 2;

    // ★別館リネン庫: リネン庫担当フロアで他スタッフ用に確保した部屋（キー: スタッフ名#階）
    private final Map<String, List<FileProcessor.Room>> reservedRooms = new HashMap<>();

    // ★別館リネン庫: 処理中の全スタッフ割り当て（同じフロアの他スタッフの取り方を試算するため）
    private List<AdaptiveRoomOptimizer.StaffAssignment> currentAssignments = new ArrayList<>();

    public RoomNumberAssigner(FileProcessor.CleaningData cleaningData) {
        this.cleaningData = cleaningData;
    }

    /**
     * ★★★本館ツイン統合: 直近の assignDetailedRooms で発生したツイン警告を返す。
     * 空リストなら全スタッフが本館ツイン1室以下に収まっている。
     */
    public List<String> getTwinWarnings() {
        return new ArrayList<>(twinWarnings);
    }

    /**
     * ★レイトアウト: 直近の assignDetailedRooms で発生したレイトアウト警告を返す。
     * 空リストなら大浴場清掃スタッフにレイトアウト部屋は割り当てられていない。
     */
    public List<String> getLateOutWarnings() {
        return new ArrayList<>(lateOutWarnings);
    }

    /**
     * ★除外タイプ: 直近の assignDetailedRooms で、除外タイプを守れず緩めて割り当てた警告を返す。
     * 空リストなら全スタッフが除外タイプの部屋を持っていない。
     */
    public List<String> getExcludedTypeWarnings() {
        return new ArrayList<>(excludedTypeWarnings);
    }

    /**
     * ★指定部屋: 直近の assignDetailedRooms で、指定部屋を指定のスタッフへ割り当てられなかった警告を返す。
     * 空リストなら指定部屋はすべて指定どおりに割り当て済み。
     */
    public List<String> getSpecifiedRoomWarnings() {
        return new ArrayList<>(specifiedRoomWarnings);
    }

    /**
     * ★未割り当て表示: 直近の assignDetailedRooms で未割り当てに残った部屋を返す。
     * 空リストなら全部屋が割り当て済み。
     */
    public List<FileProcessor.Room> getUnassignedRooms() {
        return new ArrayList<>(unassignedRooms);
    }

    /**
     * 詳細部屋割り当てを実行
     * @param assignments スタッフ割り当て結果
     * @return スタッフ名をキーとした部屋リストのマップ
     */
    public Map<String, List<FileProcessor.Room>> assignDetailedRooms(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments) {

        Map<String, List<FileProcessor.Room>> result = new HashMap<>();

        // ★★★本館ツイン統合: 前回実行分の警告をクリア
        twinWarnings.clear();
        lateOutWarnings.clear();  // ★レイトアウト: 前回実行分の警告をクリア
        unassignedRooms.clear();  // ★未割り当て表示: 前回実行分をクリア
        excludedTypeWarnings.clear();  // ★除外タイプ: 前回実行分の警告をクリア
        // ★除外タイプ: スタッフごとの除外タイプを取得（未設定時は空＝従来動作）
        this.excludedRoomTypes = AdaptiveRoomOptimizer.getStaffExcludedRoomTypes();
        annexLinenLowSide.clear(); // ★別館リネン庫: 前回実行分をクリア
        reservedRooms.clear();
        this.currentAssignments = assignments;

        // ★★必須清掃: 「必ず割り振る部屋」を取得（未設定時は空セット＝従来動作）
        this.requiredRooms = AdaptiveRoomOptimizer.getRequiredCleaningRooms();
        if (!requiredRooms.isEmpty()) {
            LOGGER.info("必須清掃部屋: " + requiredRooms.size() + "室を各フロアで優先的に割り当てます");
        }

        // ★指定部屋: スタッフごとの「必ず清掃する部屋」を取得（未設定時は空＝従来動作）。
        //   必ず清掃する部屋のため、必須清掃部屋と同じく各フロアで優先的に取得し、未割り当てへ戻さない。
        specifiedRoomWarnings.clear();
        this.specifiedRooms = AdaptiveRoomOptimizer.getStaffSpecifiedRooms();
        for (List<FileProcessor.Room> rooms : specifiedRooms.values()) {
            for (FileProcessor.Room room : rooms) requiredRooms.add(room.roomNumber);
        }

        // 清掃対象の全部屋をプール
        List<FileProcessor.Room> availableRooms = new ArrayList<>(cleaningData.roomsToClean);

        LOGGER.info("部屋番号割り当て開始。利用可能部屋数: " + availableRooms.size());

        // ★別館リネン庫: リネン庫担当フロアを先に確定させる（1巡目）。
        //   他スタッフが先に昇順で取ると、別館では末尾09・10付近（リネン庫の両隣）まで
        //   取られてしまい、リネン庫担当がリネン庫から遠い部屋になるため。
        //   本館は「リネン庫担当=大きい順／他=小さい順」で取り合わないため、結果は従来と同じ。
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (!assignment.isLinenClosetCleaning || assignment.getLinenClosetFloors().isEmpty()) continue;
            List<FileProcessor.Room> linenFloorRooms = assignRoomsToStaff(
                    assignment, availableRooms, assignment.bathCleaningType, true);
            result.put(assignment.staff.name, linenFloorRooms);
            availableRooms.removeAll(linenFloorRooms);
        }

        // 各スタッフの割り当てに対して具体的な部屋を割り当て（2巡目: リネン庫担当フロア以外）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            // ★修正: 大浴清掃タイプを渡す
            List<FileProcessor.Room> restRooms = assignRoomsToStaff(
                    assignment, availableRooms, assignment.bathCleaningType, false);

            // 割り当てた部屋を利用可能プールから削除
            availableRooms.removeAll(restRooms);

            List<FileProcessor.Room> assignedRooms = result.computeIfAbsent(
                    assignment.staff.name, k -> new ArrayList<>());
            assignedRooms.addAll(restRooms);
            sortAssignedRooms(assignment, assignedRooms);

            LOGGER.info(String.format("%s に %d室を割り当て。残り: %d室",
                    assignment.staff.name, assignedRooms.size(), availableRooms.size()));
        }

        // ★新規: 未割り当てに連泊部屋が残っている場合、割り当て済みの非連泊部屋と入れ替えて救済
        // （連泊部屋は必ず清掃が必要なため、未割り当てに残すのはチェックアウト等の部屋のみとする）
        rescueStayoverRooms(assignments, result, availableRooms);

        // ★★★本館ツイン統合: 本館ツインを2室以上持つスタッフを同一フロア内交換で解消（1人1部屋まで）
        normalizeMainTwins(assignments, result);

        // ★除外タイプ: 除外タイプの部屋を持つスタッフを同一フロア内交換で解消（できない場合は緩めて警告）
        avoidExcludedRoomTypes(assignments, result, availableRooms);

        // ★レイトアウト: 大浴場清掃スタッフに割り当てられたレイトアウト部屋を同一フロア内交換で他スタッフへ移す
        avoidLateOutForBathStaff(assignments, result);

        // ★指定部屋: 指定部屋を指定のスタッフへ同一フロア内交換で移す（他の調整より優先するため最後に行う）
        enforceSpecifiedRooms(assignments, result, availableRooms);

        if (!availableRooms.isEmpty()) {
            // ★未割り当て表示: 呼び出し元が処理ログに表示できるよう記録
            unassignedRooms.addAll(availableRooms);
            unassignedRooms.sort(Comparator.comparing(r -> r.roomNumber));

            long stayoverLeft = availableRooms.stream()
                    .filter(r -> "3".equals(r.roomStatus)).count();
            if (stayoverLeft > 0) {
                LOGGER.warning("未割り当て部屋が残っています: " + availableRooms.size()
                        + "室（うち連泊: " + stayoverLeft + "室 ※同一階に入れ替え可能な非連泊部屋がありませんでした）");
            } else {
                LOGGER.warning("未割り当て部屋が残っています: " + availableRooms.size() + "室（連泊部屋なし）");
            }
            unassignedRooms.forEach(r -> LOGGER.warning("  未割り当て: " + r.toString()));
        }

        return result;
    }

    /**
     * 特定のスタッフに部屋を割り当て
     * linenFloorsOnly=true: このスタッフのリネン庫担当フロアのみ／false: それ以外のフロアのみ
     * ★修正: リネン庫担当フロアのみ部屋番号を大きい順に割り当て
     * （リネン庫担当でないフロアは通常の昇順を維持）
     */
    private List<FileProcessor.Room> assignRoomsToStaff(
            AdaptiveRoomOptimizer.StaffAssignment assignment,
            List<FileProcessor.Room> availableRooms,
            AdaptiveRoomOptimizer.BathCleaningType bathCleaningType,
            boolean linenFloorsOnly) {

        List<FileProcessor.Room> assignedRooms = new ArrayList<>();

        // ★修正: リネン庫担当フロアのみ部屋番号を大きい順に割り当て
        boolean isLinenClosetStaff = assignment.isLinenClosetCleaning;
        Set<Integer> linenFloorSet = new HashSet<>(assignment.getLinenClosetFloors());

        if (linenFloorsOnly && isLinenClosetStaff && !linenFloorSet.isEmpty()) {
            LOGGER.info(String.format("%s はリネン庫清掃スタッフのため、リネン庫担当フロア(%s)の部屋番号を大きい順に割り当てます",
                    assignment.staff.name, assignment.getLinenClosetFloorsDisplay()));
        }

        // 階ごとに処理
        for (int floor : assignment.floors) {
            // ★別館リネン庫: 1巡目はリネン庫担当フロアのみ、2巡目はそれ以外のフロアのみ処理する
            if (linenFloorSet.contains(floor) != linenFloorsOnly) continue;

            // ★別館リネン庫: リネン庫担当フロアの割り当て時に確保済みの部屋があればそのまま使う
            List<FileProcessor.Room> reserved = reservedRooms.get(annexLinenKey(assignment.staff.name, floor));
            if (!linenFloorsOnly && reserved != null) {
                assignedRooms.addAll(reserved);
                continue;
            }

            AdaptiveRoomOptimizer.RoomAllocation allocation = assignment.roomsByFloor.get(floor);
            if (allocation == null) continue;

            // この階の利用可能な部屋を取得
            List<FileProcessor.Room> floorRooms = availableRooms.stream()
                    .filter(room -> room.floor == floor)
                    .collect(Collectors.toList());

            if (floorRooms.isEmpty()) {
                LOGGER.warning("階 " + floor + " に利用可能な部屋がありません");
                continue;
            }

            // ★修正: リネン庫担当フロアのみリネン庫に近い側から割り当て
            // ★★必須清掃: 必須部屋を先頭に配置する。必須部屋グループ内・非必須グループ内の
            //   並びは従来どおり（本館リネン庫担当フロア=降順、それ以外=昇順）を維持する。
            //   （割り当て室数はCP-SATが決めた数のまま変わらず、どの部屋番号を取るかの優先順のみ変化）
            // ★別館リネン庫: 別館のリネン庫は末尾09と10の間（フロアの中央）にあるため、
            //   リネン庫担当は必ず09または10から取り始める。09側・10側に何室ずつ取るかは、
            //   同じフロアの他スタッフも含めて「誰も端から端へ移動しない」組み合わせを選ぶ。
            boolean isMainFloor = "本館".equals(floorRooms.get(0).building);
            List<FileProcessor.Room> pickedRooms;
            if (linenFloorSet.contains(floor) && !isMainFloor) {
                pickedRooms = pickAnnexLinenRooms(assignment, floor, floorRooms, allocation, availableRooms);
                long lowCount = pickedRooms.stream().filter(this::isAnnexLowSide).count();
                long highCount = pickedRooms.size() - lowCount;
                // 並び順: リネン庫から出て短い側を先に回り、戻って長い側へ
                boolean lowFirst = lowCount > 0 && (highCount == 0 || lowCount <= highCount);
                annexLinenLowSide.put(annexLinenKey(assignment.staff.name, floor), lowFirst);
                LOGGER.info(String.format("  %d階(別館リネン庫): 末尾09側%d室・末尾10側%d室を割り当て",
                        floor, lowCount, highCount));
            } else {
                // 本館リネン庫担当フロア: 降順（リネン庫は最大番号の隣）／通常: 昇順
                final boolean descending = linenFloorSet.contains(floor);
                floorRooms.sort((r1, r2) -> {
                    boolean req1 = requiredRooms.contains(r1.roomNumber);
                    boolean req2 = requiredRooms.contains(r2.roomNumber);
                    if (req1 != req2) return req1 ? -1 : 1;  // 必須部屋を先頭へ
                    int num1 = extractRoomNumber(r1.roomNumber);
                    int num2 = extractRoomNumber(r2.roomNumber);
                    return descending ? Integer.compare(num2, num1) : Integer.compare(num1, num2);
                });
                pickedRooms = pickRoomsForFloor(floorRooms, allocation, isMainFloor);
            }

            assignedRooms.addAll(pickedRooms);
            long ecoPicked = pickedRooms.stream().filter(r -> r.isEco).count();
            if (ecoPicked > 0) {
                LOGGER.info(String.format("  %d階: エコ%d室を割り当て", floor, ecoPicked));
            }
        }

        // ★修正: 最終ソート（リネン庫担当フロアのみ大きい順、それ以外は昇順）
        // ※救済処理（rescueStayoverRooms）後の再ソートでも使うため共通メソッド化（ロジックは従来と同一）
        sortAssignedRooms(assignment, assignedRooms);

        return assignedRooms;
    }

    /**
     * ★新規: スタッフの割り当て部屋リストを最終ソートする共通メソッド
     * （従来 assignRoomsToStaff 末尾にあったソートロジックをそのまま移設。動作は同一）
     * リネン庫担当フロアのみ部屋番号を大きい順、それ以外は昇順。
     */
    private void sortAssignedRooms(AdaptiveRoomOptimizer.StaffAssignment assignment,
                                   List<FileProcessor.Room> assignedRooms) {
        boolean isLinenClosetStaff = assignment.isLinenClosetCleaning;
        Set<Integer> linenFloorSet = new HashSet<>(assignment.getLinenClosetFloors());

        if (isLinenClosetStaff && !linenFloorSet.isEmpty()) {
            assignedRooms.sort((r1, r2) -> {
                // まず階で比較（昇順）
                int floorCompare = Integer.compare(r1.floor, r2.floor);
                if (floorCompare != 0) return floorCompare;
                // 同じ階の場合、リネン庫担当フロアならリネン庫に近い順、そうでなければ昇順
                int num1 = extractRoomNumber(r1.roomNumber);
                int num2 = extractRoomNumber(r2.roomNumber);
                if (linenFloorSet.contains(r1.floor)) {
                    if (!"本館".equals(r1.building)) {
                        // ★別館リネン庫: リネン庫の隣から、短い側→長い側の順に並べる
                        boolean lowSide = annexLinenLowSide.getOrDefault(
                                annexLinenKey(assignment.staff.name, r1.floor), Boolean.TRUE);
                        return annexLinenComparator(lowSide, false).compare(r1, r2);
                    }
                    return Integer.compare(num2, num1); // 本館: 降順
                } else {
                    return Integer.compare(num1, num2); // 昇順
                }
            });
        } else {
            // 通常スタッフ: 部屋番号順（昇順）
            assignedRooms.sort(Comparator.comparing(room -> room.roomNumber));
        }
    }

    // =====================================================
    // ★別館リネン庫: 末尾09と10の境で分ける割り当て
    // =====================================================

    private String annexLinenKey(String staffName, int floor) {
        return staffName + "#" + floor;
    }

    /** ★別館リネン庫: 部屋番号の下2桁が09以下（リネン庫より小さい側）か */
    private boolean isAnnexLowSide(FileProcessor.Room room) {
        return extractRoomNumber(room.roomNumber) % 100 <= ANNEX_LINEN_LOW_SIDE_MAX;
    }

    /**
     * ★別館リネン庫: リネン庫（末尾09と10の間）から離れていく順の比較子。
     * lowSideFirst=true : 09→01 の後に 10→大きい順
     * lowSideFirst=false: 10→大きい順 の後に 09→01
     * requiredFirst=true の場合は必須清掃部屋を先頭に置く（部屋の取得時のみ使用）。
     */
    private Comparator<FileProcessor.Room> annexLinenComparator(boolean lowSideFirst, boolean requiredFirst) {
        return (r1, r2) -> {
            if (requiredFirst) {
                boolean req1 = requiredRooms.contains(r1.roomNumber);
                boolean req2 = requiredRooms.contains(r2.roomNumber);
                if (req1 != req2) return req1 ? -1 : 1;
            }
            boolean low1 = isAnnexLowSide(r1);
            boolean low2 = isAnnexLowSide(r2);
            if (low1 != low2) return (low1 == lowSideFirst) ? -1 : 1;
            int num1 = extractRoomNumber(r1.roomNumber);
            int num2 = extractRoomNumber(r2.roomNumber);
            // 小さい側は降順（09→01）、大きい側は昇順（10→）
            return low1 ? Integer.compare(num2, num1) : Integer.compare(num1, num2);
        };
    }

    /** 必須清掃部屋を先頭に置いたうえでの部屋番号昇順（通常スタッフの取得順） */
    private Comparator<FileProcessor.Room> ascendingComparator() {
        return (r1, r2) -> {
            boolean req1 = requiredRooms.contains(r1.roomNumber);
            boolean req2 = requiredRooms.contains(r2.roomNumber);
            if (req1 != req2) return req1 ? -1 : 1;
            return Integer.compare(extractRoomNumber(r1.roomNumber), extractRoomNumber(r2.roomNumber));
        };
    }

    /**
     * ★別館リネン庫: 別館のリネン庫担当フロアの部屋割りを、同じフロアの全スタッフ分まとめて決める。
     * 戻り値はリネン庫担当の部屋。他スタッフの分は reservedRooms に確保し、2巡目でそのまま使う。
     *
     * 試す組み合わせ（他スタッフの並び順はすべての順列を試す。5人以上は割り当てリスト順のみ）:
     *   A. リネン庫担当が09側から k 室（09, 08, ...）、残りを10側から（10, 11, ...）取り、
     *      他スタッフが残りを小さい番号から順に取る（k = 0〜割り当て数）
     *   B. 全員が小さい番号から順に取る（リネン庫担当が何番目に取るかを全通り）
     *
     * 採用基準（上から順に優先）:
     *   0. リネン庫担当がリネン庫から ANNEX_LINEN_MAX_DISTANCE 室以内の部屋を含むこと
     *   1. フロア内の移動範囲（担当部屋の最小〜最大番号の幅）が最も広い人の幅が小さい
     *   2. 全員の移動範囲の合計が小さい
     *   3. リネン庫担当がリネン庫に近い
     *   4. リネン庫担当が片側だけで取り切れている
     *   5. リネン庫担当の09側が多い
     */
    private List<FileProcessor.Room> pickAnnexLinenRooms(
            AdaptiveRoomOptimizer.StaffAssignment linenStaff, int floor,
            List<FileProcessor.Room> floorRooms,
            AdaptiveRoomOptimizer.RoomAllocation allocation,
            List<FileProcessor.Room> availableRooms) {

        List<FileProcessor.Room> lowDesc = floorRooms.stream().filter(this::isAnnexLowSide)
                .sorted(annexLinenComparator(true, false)).collect(Collectors.toList());
        List<FileProcessor.Room> highAsc = floorRooms.stream().filter(r -> !isAnnexLowSide(r))
                .sorted(annexLinenComparator(false, false)).collect(Collectors.toList());
        List<FileProcessor.Room> ascending = new ArrayList<>(floorRooms);
        ascending.sort(ascendingComparator());

        // 同じフロアを担当する他スタッフ
        List<AdaptiveRoomOptimizer.StaffAssignment> others = new ArrayList<>();
        for (AdaptiveRoomOptimizer.StaffAssignment other : currentAssignments) {
            if (other == linenStaff) continue;
            // このフロアが相手のリネン庫担当フロアでもある場合は、相手も1巡目で別に取るため対象外
            if (other.getLinenClosetFloors().contains(floor)) continue;
            if (other.roomsByFloor.get(floor) == null) continue;
            // 既に確保済み（通常は発生しない）の相手は対象外
            if (reservedRooms.containsKey(annexLinenKey(other.staff.name, floor))) continue;
            others.add(other);
        }
        List<List<AdaptiveRoomOptimizer.StaffAssignment>> orders = new ArrayList<>();
        if (others.size() <= 4) {
            permute(others, 0, orders);
        } else {
            orders.add(others);
        }

        int maxK = Math.min(allocation.getTotalRooms(), lowDesc.size());
        long[] bestScore = null;
        List<FileProcessor.Room> bestLinenPick = null;
        Map<String, List<FileProcessor.Room>> bestOtherPicks = null;

        for (List<AdaptiveRoomOptimizer.StaffAssignment> order : orders) {
            // 候補A: k = 0..maxK ／ 候補B: リネン庫担当が before 人の後に昇順で取る
            for (int c = 0; c <= maxK + order.size() + 1; c++) {
                List<FileProcessor.Room> remaining = new ArrayList<>(ascending);
                Map<String, List<FileProcessor.Room>> otherPicks = new HashMap<>();
                List<FileProcessor.Room> linenPick;
                int before = 0; // リネン庫担当より先に取る他スタッフの人数

                if (c <= maxK) {
                    // 取得順: 09側の先頭c室 → 10側（昇順） → 09側の残り（降順）。必須清掃部屋は先頭へ
                    List<FileProcessor.Room> linenOrder = new ArrayList<>(lowDesc.subList(0, c));
                    linenOrder.addAll(highAsc);
                    linenOrder.addAll(lowDesc.subList(c, lowDesc.size()));
                    linenOrder.sort((r1, r2) -> Boolean.compare(
                            requiredRooms.contains(r2.roomNumber), requiredRooms.contains(r1.roomNumber)));
                    linenPick = pickRoomsForFloor(linenOrder, allocation, false);
                } else {
                    before = c - maxK - 1;
                    for (int i = 0; i < before; i++) {
                        AdaptiveRoomOptimizer.StaffAssignment other = order.get(i);
                        List<FileProcessor.Room> pick = pickRoomsForFloor(
                                remaining, other.roomsByFloor.get(floor), false);
                        remaining.removeAll(pick);
                        otherPicks.put(other.staff.name, pick);
                    }
                    linenPick = pickRoomsForFloor(remaining, allocation, false);
                }
                remaining.removeAll(linenPick);

                for (int i = before; i < order.size(); i++) {
                    AdaptiveRoomOptimizer.StaffAssignment other = order.get(i);
                    List<FileProcessor.Room> pick = pickRoomsForFloor(
                            remaining, other.roomsByFloor.get(floor), false);
                    remaining.removeAll(pick);
                    otherPicks.put(other.staff.name, pick);
                }

                long maxSpan = roomSpan(linenPick);
                long sumSpan = maxSpan;
                for (List<FileProcessor.Room> pick : otherPicks.values()) {
                    long span = roomSpan(pick);
                    maxSpan = Math.max(maxSpan, span);
                    sumSpan += span;
                }
                long distance = Long.MAX_VALUE; // リネン庫との間にある部屋数（最も近い担当部屋）
                for (FileProcessor.Room room : linenPick) {
                    int idx = isAnnexLowSide(room) ? lowDesc.indexOf(room) : highAsc.indexOf(room);
                    distance = Math.min(distance, idx);
                }
                long lowCount = linenPick.stream().filter(this::isAnnexLowSide).count();
                long straddle = Math.min(lowCount, linenPick.size() - lowCount);
                long tooFar = distance > ANNEX_LINEN_MAX_DISTANCE ? 1 : 0;
                long[] score = {tooFar, maxSpan, sumSpan, distance, straddle, -lowCount};

                if (bestScore == null || Arrays.compare(score, bestScore) < 0) {
                    bestScore = score;
                    bestLinenPick = linenPick;
                    bestOtherPicks = otherPicks;
                }
            }
        }

        if (bestLinenPick == null) return new ArrayList<>();

        // 他スタッフの分を確保（2巡目でこのフロアはこの部屋をそのまま使う）
        for (Map.Entry<String, List<FileProcessor.Room>> entry : bestOtherPicks.entrySet()) {
            reservedRooms.put(annexLinenKey(entry.getKey(), floor), entry.getValue());
            // 確保した部屋は直ちにプールから外す（後続のスタッフが同じ部屋を取らないように）
            availableRooms.removeAll(entry.getValue());
        }
        return bestLinenPick;
    }

    /** リストの全順列を out に追加する */
    private <T> void permute(List<T> items, int start, List<List<T>> out) {
        if (start >= items.size()) {
            out.add(new ArrayList<>(items));
            return;
        }
        for (int i = start; i < items.size(); i++) {
            Collections.swap(items, start, i);
            permute(items, start + 1, out);
            Collections.swap(items, start, i);
        }
    }

    /** 部屋リストの移動範囲（最小〜最大の部屋番号の幅）。空なら0。 */
    private long roomSpan(List<FileProcessor.Room> rooms) {
        if (rooms.isEmpty()) return 0;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (FileProcessor.Room room : rooms) {
            int num = extractRoomNumber(room.roomNumber);
            min = Math.min(min, num);
            max = Math.max(max, num);
        }
        return max - min;
    }

    /**
     * ソート済みのフロア部屋リストから、割り当て数どおりに先頭から部屋を取得する。
     * 本館はタイプ不問。別館はS・D（AND）を同枠として連続で取り、T・FDのみタイプ別に厳密。
     * エコ部屋は別枠（allocation.ecoRooms）。引数のリストは変更しない。
     */
    private List<FileProcessor.Room> pickRoomsForFloor(
            List<FileProcessor.Room> sortedFloorRooms,
            AdaptiveRoomOptimizer.RoomAllocation allocation,
            boolean isMainFloor) {

        List<FileProcessor.Room> picked = new ArrayList<>();

        // ★★★本館ツイン統合: 本館フロアはタイプ（S/T等）を区別せず、ソート順にそのまま取得する。
        //   本館ツインは各フロアの最大番号のため、リネン庫担当フロア（降順）では
        //   リネン庫担当が自然にツインを先頭で取得する。別館は従来どおりタイプ別に厳密。
        if (isMainFloor) {
            int normalCount = allocation.roomCounts.values().stream()
                    .mapToInt(Integer::intValue).sum();
            int assigned = 0;
            for (FileProcessor.Room room : sortedFloorRooms) {
                if (assigned >= normalCount) break;
                if (!room.isEco) {
                    picked.add(room);
                    assigned++;
                }
            }
        } else {
            // ★AND連続化: 別館ダブル（AND→D）はシングル系（ANS/ABF/AKS→S）と同枠で扱い、
            //   部屋番号の並びが連続するようにソート順のまま取得する（S/Dはポイントも同一）。
            //   T（ANT/ADT）・FDは従来どおりタイプ別に厳密。
            int sdCount = allocation.roomCounts.getOrDefault("S", 0)
                    + allocation.roomCounts.getOrDefault("D", 0);
            int sdAssigned = 0;
            for (FileProcessor.Room room : sortedFloorRooms) {
                if (sdAssigned >= sdCount) break;
                String mapped = mapRoomType(room.roomType);
                if (!room.isEco && ("S".equals(mapped) || "D".equals(mapped))
                        && !picked.contains(room)) {
                    picked.add(room);
                    sdAssigned++;
                }
            }
            for (Map.Entry<String, Integer> entry : allocation.roomCounts.entrySet()) {
                String roomType = entry.getKey();
                if ("S".equals(roomType) || "D".equals(roomType)) continue; // S/D統合枠で処理済み
                int count = entry.getValue();
                int assigned = 0;
                for (FileProcessor.Room room : sortedFloorRooms) {
                    if (assigned >= count) break;
                    if (!room.isEco && mapRoomType(room.roomType).equals(roomType)
                            && !picked.contains(room)) {
                        picked.add(room);
                        assigned++;
                    }
                }
            }
        }

        // エコ部屋の割り当て（allocation.ecoRoomsの数だけ）
        int ecoAssigned = 0;
        for (FileProcessor.Room room : sortedFloorRooms) {
            if (ecoAssigned >= allocation.ecoRooms) break;
            if (room.isEco) {
                picked.add(room);
                ecoAssigned++;
            }
        }

        return picked;
    }

    /**
     * ★新規: 未割り当てに残った連泊部屋（roomStatus="3"）を救済する
     *
     * 連泊部屋は必ず清掃（割り当て）が必要なため、未割り当てプールに連泊部屋が
     * 残っている場合、割り当て済みの「非連泊」部屋と1対1で入れ替える。
     * 入れ替え条件:
     *   - 同一階であること（スタッフの担当階を変えないため）
     *   - エコ区分が同一であること（エコ⇔エコ、通常⇔通常のみ）
     *   - 通常部屋の場合は部屋タイプ（S/T等）も同一であること
     * これにより、スタッフごとの部屋数・担当階・部屋タイプ内訳・エコ数は一切変化しない。
     * 全部屋が割り当て済み、または未割り当てに連泊部屋がない場合は何もしない（従来動作のまま）。
     */
    private void rescueStayoverRooms(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result,
            List<FileProcessor.Room> availableRooms) {

        // 未割り当てに残っている連泊部屋を抽出
        List<FileProcessor.Room> unassignedStayovers = availableRooms.stream()
                .filter(r -> "3".equals(r.roomStatus))
                .collect(Collectors.toList());

        if (unassignedStayovers.isEmpty()) {
            return; // 救済不要（従来動作のまま）
        }

        LOGGER.info("未割り当ての連泊部屋を検出: " + unassignedStayovers.size()
                + "室。割り当て済みの非連泊部屋との入れ替えを試みます");

        Set<String> modifiedStaffNames = new HashSet<>(); // 入れ替え後に再ソートが必要なスタッフ

        for (FileProcessor.Room stayover : unassignedStayovers) {
            String bestStaffName = null;
            int bestIndex = -1;
            int bestScore = Integer.MAX_VALUE;

            // 全スタッフの割り当て済み部屋から入れ替え候補を探す
            for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms == null) continue;

                for (int i = 0; i < staffRooms.size(); i++) {
                    FileProcessor.Room candidate = staffRooms.get(i);

                    // 連泊部屋同士の入れ替えは無意味なので対象外
                    if ("3".equals(candidate.roomStatus)) continue;
                    // ★★必須清掃: 必須部屋は入れ替えで未割り当てへ戻さない
                    //   （連泊部屋も必須部屋も「必ず清掃」のため、非必須の部屋と入れ替える）
                    if (requiredRooms.contains(candidate.roomNumber)) continue;
                    // 同一階のみ（担当階を変えない）
                    if (candidate.floor != stayover.floor) continue;
                    // エコ区分は必ず一致（エコ数を変えない）
                    if (candidate.isEco != stayover.isEco) continue;

                    boolean typeMatches = mapRoomType(candidate.roomType)
                            .equals(mapRoomType(stayover.roomType));
                    // 通常部屋は部屋タイプ一致が必須（タイプ内訳を変えない）
                    if (!candidate.isEco && !typeMatches) continue;

                    // スコア: タイプ一致を優先し、部屋番号が近いものを選ぶ
                    // （エコ部屋は元の割り当てロジック同様タイプ不問だが、一致する方を優先）
                    int score = (typeMatches ? 0 : 1_000_000)
                            + Math.abs(extractRoomNumber(candidate.roomNumber)
                            - extractRoomNumber(stayover.roomNumber));

                    if (score < bestScore) {
                        bestScore = score;
                        bestStaffName = assignment.staff.name;
                        bestIndex = i;
                    }
                }
            }

            if (bestStaffName != null) {
                List<FileProcessor.Room> staffRooms = result.get(bestStaffName);
                FileProcessor.Room replaced = staffRooms.get(bestIndex);

                // 入れ替え実行: 連泊部屋を割り当て、非連泊部屋を未割り当てへ戻す
                staffRooms.set(bestIndex, stayover);
                availableRooms.remove(stayover);
                availableRooms.add(replaced);
                modifiedStaffNames.add(bestStaffName);

                LOGGER.info(String.format("連泊部屋を救済: %s を %s に割り当て（%s は未割り当てへ）",
                        stayover.roomNumber, bestStaffName, replaced.roomNumber));
            } else {
                LOGGER.warning("連泊部屋 " + stayover.roomNumber
                        + " (" + stayover.floor + "階) の入れ替え候補が見つかりませんでした"
                        + "（同一階・同一区分の非連泊割り当て部屋なし）");
            }
        }

        // 入れ替えが発生したスタッフの部屋リストを再ソート（従来と同じソート規則を適用）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (modifiedStaffNames.contains(assignment.staff.name)) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms != null) {
                    sortAssignedRooms(assignment, staffRooms);
                }
            }
        }
    }

    // =====================================================
    // ★レイトアウト: 大浴場清掃スタッフへの割り当て回避
    // =====================================================

    /**
     * ★レイトアウト: 大浴場清掃スタッフ（bathCleaningType != NONE）に割り当てられた
     * レイトアウト部屋を、同一フロアの非大浴場スタッフの部屋と1対1交換して移す。
     *
     * 交換条件（rescueStayoverRooms と同じ安全性モデル）:
     *   - 受け手は bathCleaningType == NONE のスタッフ
     *   - 差し出す部屋はレイトアウト部屋と同一階（担当階を変えない）
     *   - エコ区分が同一（エコ数を変えない）
     *   - 通常部屋は部屋タイプ（S/T等）も同一（タイプ内訳を変えない。
     *     ツイン⇔ツイン交換となるため本館ツイン正規化の結果も保たれる）
     *   - 差し出す部屋自身がレイトアウト部屋でないこと
     * これによりスタッフごとの部屋数・担当階・タイプ内訳・エコ数は一切変化しない。
     *
     * 交換相手が見つからない場合はベストエフォートとして許容し、
     * lateOutWarnings に警告を記録する。レイトアウト設定が無い場合は何もしない。
     */
    private void avoidLateOutForBathStaff(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result) {

        Map<String, String> lateOutRooms = cleaningData.lateOutRooms;
        if (lateOutRooms == null || lateOutRooms.isEmpty()) {
            return; // レイトアウト設定なし（従来動作のまま）
        }

        Set<String> modifiedStaffNames = new HashSet<>();

        for (AdaptiveRoomOptimizer.StaffAssignment giver : assignments) {
            if (giver.bathCleaningType == AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;

            List<FileProcessor.Room> giverRooms = result.get(giver.staff.name);
            if (giverRooms == null) continue;

            // このスタッフが担当しているレイトアウト部屋を抽出
            List<FileProcessor.Room> lateRoomsOfGiver = giverRooms.stream()
                    .filter(r -> lateOutRooms.containsKey(r.roomNumber))
                    .collect(Collectors.toList());
            if (lateRoomsOfGiver.isEmpty()) continue;

            LOGGER.info(String.format("レイトアウト回避: 大浴場清掃スタッフ %s がレイトアウト部屋%d室を保持 → 同一フロア内交換を試行",
                    giver.staff.name, lateRoomsOfGiver.size()));

            for (FileProcessor.Room lateRoom : lateRoomsOfGiver) {
                AdaptiveRoomOptimizer.StaffAssignment bestReceiver = null;
                int bestIndex = -1;
                int bestScore = Integer.MAX_VALUE;

                for (AdaptiveRoomOptimizer.StaffAssignment receiver : assignments) {
                    if (receiver.bathCleaningType != AdaptiveRoomOptimizer.BathCleaningType.NONE) continue;

                    List<FileProcessor.Room> receiverRooms = result.get(receiver.staff.name);
                    if (receiverRooms == null) continue;

                    for (int i = 0; i < receiverRooms.size(); i++) {
                        FileProcessor.Room candidate = receiverRooms.get(i);

                        // レイトアウト部屋同士の交換は無意味なので対象外
                        if (lateOutRooms.containsKey(candidate.roomNumber)) continue;
                        // 同一階のみ（担当階を変えない）
                        if (candidate.floor != lateRoom.floor) continue;
                        // エコ区分は必ず一致（エコ数を変えない）
                        if (candidate.isEco != lateRoom.isEco) continue;

                        boolean typeMatches = mapRoomType(candidate.roomType)
                                .equals(mapRoomType(lateRoom.roomType));
                        // 通常部屋は部屋タイプ一致が必須（タイプ内訳・ツイン正規化を変えない）
                        if (!candidate.isEco && !typeMatches) continue;

                        // スコア: タイプ一致を優先し、部屋番号が近いものを選ぶ
                        int score = (typeMatches ? 0 : 1_000_000)
                                + Math.abs(extractRoomNumber(candidate.roomNumber)
                                - extractRoomNumber(lateRoom.roomNumber));

                        if (score < bestScore) {
                            bestScore = score;
                            bestReceiver = receiver;
                            bestIndex = i;
                        }
                    }
                }

                if (bestReceiver != null) {
                    List<FileProcessor.Room> receiverRooms = result.get(bestReceiver.staff.name);
                    FileProcessor.Room giveBack = receiverRooms.get(bestIndex);

                    // 1対1交換
                    receiverRooms.set(bestIndex, lateRoom);
                    giverRooms.set(giverRooms.indexOf(lateRoom), giveBack);

                    modifiedStaffNames.add(giver.staff.name);
                    modifiedStaffNames.add(bestReceiver.staff.name);

                    LOGGER.info(String.format("  %d階: レイトアウト%s(%s) ⇔ %s(%s) を交換",
                            lateRoom.floor, lateRoom.roomNumber, giver.staff.name,
                            giveBack.roomNumber, bestReceiver.staff.name));
                } else {
                    String warn = String.format(
                            "レイトアウト部屋 %s (%d階, %s以降清掃) は大浴場清掃スタッフ %s の担当のままです"
                                    + "（同一階に交換可能な非大浴場スタッフの部屋なし・許容）",
                            lateRoom.roomNumber, lateRoom.floor,
                            lateOutRooms.get(lateRoom.roomNumber), giver.staff.name);
                    lateOutWarnings.add(warn);
                    LOGGER.warning("レイトアウト警告: " + warn);
                }
            }
        }

        // 交換が発生したスタッフの部屋リストを再ソート（従来と同じソート規則を適用）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (modifiedStaffNames.contains(assignment.staff.name)) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms != null) {
                    sortAssignedRooms(assignment, staffRooms);
                }
            }
        }
    }

    // =====================================================
    // ★★★本館ツイン統合: ツイン正規化（1人1部屋まで）
    // =====================================================

    /**
     * 本館ツイン（通常清掃・非ECO）を2室以上持つスタッフを検出し、
     * 同一フロア内で「ツイン ⇔ シングル等」の1対1交換を行って1室以下に正規化する。
     *
     * ★★必須清掃: この交換は「割り当て済みスタッフ同士」の1対1入れ替えのため、
     * どちらの部屋も割り当て済みのまま維持される。必須清掃部屋が未割り当てへ
     * 戻ることはないため、必須清掃機能への影響はない（ガード不要）。
     *
     * 交換条件（受け手側）:
     *  - 同じフロアに通常清掃部屋（非ECO・非ツイン）を1室以上持っていること
     *  - 本館ツインをまだ1室も持っていないこと（交換後も1人1部屋を維持）
     * 交換は同一フロア・1対1のため、全スタッフの部屋数・担当階・エコ数は不変
     * （スタッフ間の清掃数の均等性への影響はゼロ）。
     *
     * 手放す優先順位:
     *  - リネン庫担当は、リネン庫担当フロア以外のツインを先に手放す
     *    （リネン庫フロアのツインは降順ルール上の自然な1室目のため優先的に残す）
     *  - 受け手が見つからないツインは飛ばし、渡せるツインから渡す
     *
     * どうしても解消できない場合（同一フロアに交換相手が存在しない等）は
     * 2室以上を許容し、twinWarnings に警告を記録して処理を継続する。
     */
    private void normalizeMainTwins(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result) {

        Set<String> modifiedStaffNames = new HashSet<>();

        for (AdaptiveRoomOptimizer.StaffAssignment giver : assignments) {
            List<FileProcessor.Room> giverRooms = result.get(giver.staff.name);
            if (giverRooms == null) continue;

            List<FileProcessor.Room> twins = collectMainTwins(giverRooms);
            if (twins.size() <= 1) continue;

            LOGGER.info(String.format("本館ツイン正規化: %s が本館ツイン%d室を保持 → 同一フロア内交換を試行",
                    giver.staff.name, twins.size()));

            // 手放す候補の優先順位付け
            Set<Integer> linenFloorSet = new HashSet<>(giver.getLinenClosetFloors());
            List<FileProcessor.Room> giveCandidates = new ArrayList<>(twins);
            giveCandidates.sort((a, b) -> {
                boolean aLinen = linenFloorSet.contains(a.floor);
                boolean bLinen = linenFloorSet.contains(b.floor);
                if (aLinen != bLinen) return aLinen ? 1 : -1; // 非リネン庫フロアのツインを先に手放す
                return Integer.compare(b.floor, a.floor);      // 同条件なら上の階のツインから手放す
            });

            for (FileProcessor.Room twin : giveCandidates) {
                if (collectMainTwins(giverRooms).size() <= 1) break; // 1室以下になったら終了

                boolean swapped = trySwapTwinWithSameFloorStaff(
                        giver, twin, assignments, result, modifiedStaffNames);
                if (!swapped) {
                    LOGGER.info(String.format("  %d階のツイン%s: 交換相手なし（スキップ）",
                            twin.floor, twin.roomNumber));
                }
            }

            // 解消できたか最終確認
            List<FileProcessor.Room> remaining = collectMainTwins(giverRooms);
            if (remaining.size() > 1) {
                String floorsText = remaining.stream()
                        .map(r -> r.floor + "階" + r.roomNumber)
                        .collect(Collectors.joining(", "));
                String warn = String.format(
                        "%s: 本館ツインを%d室保持したままです（%s）。同一フロアに交換可能なスタッフ"
                                + "（ツイン0かつ非ECO通常部屋あり）が見つかりませんでした（許容・警告のみ）",
                        giver.staff.name, remaining.size(), floorsText);
                twinWarnings.add(warn);
                LOGGER.warning("本館ツイン警告: " + warn);
            }
        }

        // 交換が発生したスタッフの部屋リストを再ソート（従来と同じソート規則を適用）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (modifiedStaffNames.contains(assignment.staff.name)) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms != null) {
                    sortAssignedRooms(assignment, staffRooms);
                }
            }
        }

        if (twinWarnings.isEmpty()) {
            LOGGER.info("本館ツイン正規化: 全スタッフが本館ツイン1室以下です");
        }
    }

    /**
     * ★★★本館ツイン統合: 指定ツイン1室を、同一フロアの受け手候補のシングル等と1対1交換する。
     * 受け手候補が複数いる場合は、返してもらう部屋番号が最大（＝ツインに最も近く、
     * 双方の部屋の連続性が保たれやすい）スタッフを採用する。成功時 true。
     */
    private boolean trySwapTwinWithSameFloorStaff(
            AdaptiveRoomOptimizer.StaffAssignment giver,
            FileProcessor.Room twin,
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result,
            Set<String> modifiedStaffNames) {

        AdaptiveRoomOptimizer.StaffAssignment bestReceiver = null;
        FileProcessor.Room bestGiveBack = null;

        for (AdaptiveRoomOptimizer.StaffAssignment receiver : assignments) {
            if (receiver.staff.name.equals(giver.staff.name)) continue;
            List<FileProcessor.Room> receiverRooms = result.get(receiver.staff.name);
            if (receiverRooms == null) continue;

            // 受け手条件1: 本館ツインをまだ1室も持っていない（交換後も1人1部屋を維持）
            if (!collectMainTwins(receiverRooms).isEmpty()) continue;

            // ★除外タイプ: 受け手がこのツインのタイプを除外している場合は渡さない
            if (isExcludedFor(receiver.staff.name, twin)) continue;

            // 受け手条件2: 同一フロアに非ECO・非ツインの通常部屋を持つ
            //   → その中で最大番号の部屋を返してもらう（連続性維持）
            FileProcessor.Room giveBack = null;
            for (FileProcessor.Room room : receiverRooms) {
                if (room.floor != twin.floor) continue;
                if (room.isEco) continue;
                if (isMainTwinRoom(room)) continue;
                // ★除外タイプ: 渡し手が除外しているタイプの部屋は返してもらわない
                if (isExcludedFor(giver.staff.name, room)) continue;
                if (giveBack == null
                        || extractRoomNumber(room.roomNumber) > extractRoomNumber(giveBack.roomNumber)) {
                    giveBack = room;
                }
            }
            if (giveBack == null) continue;

            if (bestGiveBack == null
                    || extractRoomNumber(giveBack.roomNumber) > extractRoomNumber(bestGiveBack.roomNumber)) {
                bestReceiver = receiver;
                bestGiveBack = giveBack;
            }
        }

        if (bestReceiver == null) return false;

        List<FileProcessor.Room> giverRooms = result.get(giver.staff.name);
        List<FileProcessor.Room> receiverRooms = result.get(bestReceiver.staff.name);

        giverRooms.remove(twin);
        giverRooms.add(bestGiveBack);
        receiverRooms.remove(bestGiveBack);
        receiverRooms.add(twin);

        modifiedStaffNames.add(giver.staff.name);
        modifiedStaffNames.add(bestReceiver.staff.name);

        LOGGER.info(String.format("  %d階: ツイン%s(%s) ⇔ シングル等%s(%s) を交換",
                twin.floor, twin.roomNumber, giver.staff.name,
                bestGiveBack.roomNumber, bestReceiver.staff.name));
        return true;
    }

    // =====================================================
    // ★除外タイプ: スタッフごとの「割り振らない部屋タイプ」（建物別・通常清掃のみ）
    // =====================================================

    /** ★除外タイプ: 指定スタッフにとって、この部屋が除外タイプ（通常清掃・非ECO）か */
    private boolean isExcludedFor(String staffName, FileProcessor.Room room) {
        if (room.isEco) return false;
        Set<String> types = excludedRoomTypes.get(staffName);
        if (types == null || types.isEmpty()) return false;
        boolean isMain = "本館".equals(room.building);
        if (types.contains(NormalRoomDistributionDialog.StaffDistribution.excludedTypeKey(
                isMain, mapRoomType(room.roomType)))) return true;
        // 禁煙/喫煙/電子タバコの指定は本館のみ（別館は全室禁煙のため対象外）
        return isMain && room.rawRoomType != null
                && types.contains(NormalRoomDistributionDialog.StaffDistribution.excludedTypeKey(
                        true, PendingRoomChangeStore.smokingClass(room.rawRoomType)));
    }

    /**
     * ★除外タイプ: 2つの部屋を1対1で入れ替えても、部屋数の内訳（負荷）が変わらないか。
     * 本館はタイプ不問で部屋数を数えるため常に可。
     * 別館はS・Dが同枠のためS⇔Dは可、それ以外は同じタイプ同士のみ可。
     */
    private boolean isSwappablePair(FileProcessor.Room a, FileProcessor.Room b) {
        if (a.floor != b.floor || a.isEco || b.isEco) return false;
        if ("本館".equals(a.building)) return true;
        String ta = mapRoomType(a.roomType);
        String tb = mapRoomType(b.roomType);
        boolean aSd = "S".equals(ta) || "D".equals(ta);
        boolean bSd = "S".equals(tb) || "D".equals(tb);
        return (aSd && bSd) || ta.equals(tb);
    }

    /** ★除外タイプ: 部屋 out を手放して部屋 in を受け取った後も、本館ツインが1室以下に収まるか */
    private boolean keepsMainTwinLimit(List<FileProcessor.Room> staffRooms,
                                       FileProcessor.Room out, FileProcessor.Room in) {
        if (!isMainTwinRoom(in) || isMainTwinRoom(out)) return true;  // ツインが増えない
        return collectMainTwins(staffRooms).isEmpty();
    }

    /**
     * 除外タイプの部屋（通常清掃・非ECO）を持つスタッフを検出し、同一フロア内の1対1交換で解消する。
     *
     * 交換相手（優先順）:
     *  1. 同じフロアの他スタッフの通常清掃部屋
     *     - 受け取る部屋が自分の除外タイプでないこと
     *     - 渡す部屋が相手の除外タイプでないこと
     *     - 交換後も双方が本館ツイン1室以下であること
     *  2. 同じフロアの未割り当ての通常清掃部屋
     *     - 手放す部屋が連泊（必ず清掃）・必須清掃部屋でないこと
     * いずれも1対1の入れ替えで、本館はタイプ不問・別館はS⇔D（同枠）または同タイプ同士のみのため、
     * 各スタッフの部屋数・担当階・エコ数・ツイン数は変わらない。
     * 複数候補がある場合は、手放す部屋に部屋番号が最も近い部屋を選ぶ（部屋の連続性を保つため）。
     *
     * 交換相手がいない場合は除外を緩めてそのまま割り当て、excludedTypeWarnings に警告を記録する。
     */
    private void avoidExcludedRoomTypes(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result,
            List<FileProcessor.Room> availableRooms) {

        if (excludedRoomTypes.isEmpty()) return;

        Set<String> modifiedStaffNames = new HashSet<>();

        for (AdaptiveRoomOptimizer.StaffAssignment giver : assignments) {
            String giverName = giver.staff.name;
            List<FileProcessor.Room> giverRooms = result.get(giverName);
            if (giverRooms == null || !excludedRoomTypes.containsKey(giverName)) continue;

            List<FileProcessor.Room> targets = giverRooms.stream()
                    .filter(r -> isExcludedFor(giverName, r))
                    .collect(Collectors.toList());
            if (targets.isEmpty()) continue;

            List<FileProcessor.Room> unresolved = new ArrayList<>();

            for (FileProcessor.Room target : targets) {
                int targetNum = extractRoomNumber(target.roomNumber);

                // 1. 同じフロアの他スタッフと交換
                AdaptiveRoomOptimizer.StaffAssignment bestPartner = null;
                FileProcessor.Room bestRoom = null;
                for (AdaptiveRoomOptimizer.StaffAssignment partner : assignments) {
                    String partnerName = partner.staff.name;
                    if (partnerName.equals(giverName)) continue;
                    List<FileProcessor.Room> partnerRooms = result.get(partnerName);
                    if (partnerRooms == null) continue;
                    if (isExcludedFor(partnerName, target)) continue;

                    for (FileProcessor.Room candidate : partnerRooms) {
                        if (!isSwappablePair(target, candidate)) continue;
                        if (isExcludedFor(giverName, candidate)) continue;
                        if (!keepsMainTwinLimit(giverRooms, target, candidate)) continue;
                        if (!keepsMainTwinLimit(partnerRooms, candidate, target)) continue;
                        if (bestRoom == null
                                || Math.abs(extractRoomNumber(candidate.roomNumber) - targetNum)
                                < Math.abs(extractRoomNumber(bestRoom.roomNumber) - targetNum)) {
                            bestPartner = partner;
                            bestRoom = candidate;
                        }
                    }
                }

                if (bestRoom != null) {
                    List<FileProcessor.Room> partnerRooms = result.get(bestPartner.staff.name);
                    giverRooms.remove(target);
                    giverRooms.add(bestRoom);
                    partnerRooms.remove(bestRoom);
                    partnerRooms.add(target);
                    modifiedStaffNames.add(giverName);
                    modifiedStaffNames.add(bestPartner.staff.name);
                    LOGGER.info(String.format("除外タイプ: %d階 %s(%s・%s) ⇔ %s(%s・%s) を交換",
                            target.floor, target.roomNumber, mapRoomType(target.roomType), giverName,
                            bestRoom.roomNumber, mapRoomType(bestRoom.roomType), bestPartner.staff.name));
                    continue;
                }

                // 2. 同じフロアの未割り当て部屋と交換（連泊・必須清掃部屋は未割り当てに戻さない）
                FileProcessor.Room bestFree = null;
                if (!"3".equals(target.roomStatus) && !requiredRooms.contains(target.roomNumber)) {
                    for (FileProcessor.Room candidate : availableRooms) {
                        if (!isSwappablePair(target, candidate)) continue;
                        if (isExcludedFor(giverName, candidate)) continue;
                        if (!keepsMainTwinLimit(giverRooms, target, candidate)) continue;
                        if (bestFree == null
                                || Math.abs(extractRoomNumber(candidate.roomNumber) - targetNum)
                                < Math.abs(extractRoomNumber(bestFree.roomNumber) - targetNum)) {
                            bestFree = candidate;
                        }
                    }
                }

                if (bestFree != null) {
                    giverRooms.remove(target);
                    giverRooms.add(bestFree);
                    availableRooms.remove(bestFree);
                    availableRooms.add(target);
                    modifiedStaffNames.add(giverName);
                    LOGGER.info(String.format("除外タイプ: %d階 %s(%s・%s) ⇔ 未割り当て%s(%s) を交換",
                            target.floor, target.roomNumber, mapRoomType(target.roomType), giverName,
                            bestFree.roomNumber, mapRoomType(bestFree.roomType)));
                    continue;
                }

                unresolved.add(target);
            }

            if (!unresolved.isEmpty()) {
                String roomsText = unresolved.stream()
                        .map(r -> r.roomNumber + "(" + r.building + mapRoomType(r.roomType) + ")")
                        .collect(Collectors.joining(", "));
                String warn = String.format(
                        "%s: 除外タイプの部屋を%d室割り当てました（%s）。同じフロアに交換できる部屋がないため、"
                                + "除外を緩めています",
                        giverName, unresolved.size(), roomsText);
                excludedTypeWarnings.add(warn);
                LOGGER.warning("除外タイプ警告: " + warn);
            }
        }

        // 交換が発生したスタッフの部屋リストを再ソート（従来と同じソート規則を適用）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (modifiedStaffNames.contains(assignment.staff.name)) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms != null) {
                    sortAssignedRooms(assignment, staffRooms);
                }
            }
        }
    }

    // =====================================================
    // ★指定部屋: スタッフごとの「必ず清掃する部屋」
    // =====================================================

    /** ★指定部屋: この部屋が誰かの指定部屋か */
    private boolean isSpecifiedRoom(FileProcessor.Room room) {
        for (List<FileProcessor.Room> rooms : specifiedRooms.values()) {
            for (FileProcessor.Room r : rooms) {
                if (r.roomNumber.equals(room.roomNumber)) return true;
            }
        }
        return false;
    }

    /**
     * 指定部屋を、指定したスタッフへ同一フロア内の1対1交換で移す。
     *
     * 指定部屋を今持っているのが他スタッフの場合はそのスタッフと、未割り当ての場合は未割り当てと、
     * 指定スタッフが同じフロアで持つ通常清掃部屋1室を入れ替える。
     * 1対1の入れ替えで、本館はタイプ不問・別館はS⇔D（同枠）または同タイプ同士のみのため、
     * 各スタッフの部屋数・担当階・エコ数・別館ツイン数は変わらない。
     * 手放す部屋は、他の指定部屋を避けたうえで、本館ツイン1室以下・相手の除外タイプを守れる部屋を優先し、
     * その中で指定部屋に部屋番号が最も近い部屋を選ぶ。未割り当てへ戻す場合は連泊・必須清掃部屋を戻さない。
     *
     * 指定スタッフがそのフロアに交換できる部屋を持っていない場合は、specifiedRoomWarnings に警告を記録する。
     */
    private void enforceSpecifiedRooms(
            List<AdaptiveRoomOptimizer.StaffAssignment> assignments,
            Map<String, List<FileProcessor.Room>> result,
            List<FileProcessor.Room> availableRooms) {

        if (specifiedRooms.isEmpty()) return;

        Set<String> modifiedStaffNames = new HashSet<>();

        for (AdaptiveRoomOptimizer.StaffAssignment owner : assignments) {
            String ownerName = owner.staff.name;
            List<FileProcessor.Room> wanted = specifiedRooms.get(ownerName);
            if (wanted == null) continue;
            List<FileProcessor.Room> ownerRooms = result.computeIfAbsent(ownerName, k -> new ArrayList<>());

            for (FileProcessor.Room wantedRoom : wanted) {
                // 清掃対象のプール上の同じ部屋（部屋番号で照合）を探す
                FileProcessor.Room target = null;
                String holderName = null;  // null=未割り当て
                for (FileProcessor.Room r : ownerRooms) {
                    if (r.roomNumber.equals(wantedRoom.roomNumber)) { target = r; holderName = ownerName; break; }
                }
                if (target != null) continue;  // すでに指定スタッフが担当
                for (Map.Entry<String, List<FileProcessor.Room>> e : result.entrySet()) {
                    for (FileProcessor.Room r : e.getValue()) {
                        if (r.roomNumber.equals(wantedRoom.roomNumber)) { target = r; holderName = e.getKey(); break; }
                    }
                    if (target != null) break;
                }
                if (target == null) {
                    for (FileProcessor.Room r : availableRooms) {
                        if (r.roomNumber.equals(wantedRoom.roomNumber)) { target = r; break; }
                    }
                }
                if (target == null || target.isEco) {
                    String warn = String.format("%s: 指定部屋 %s は通常清掃の対象にないため割り当てられませんでした",
                            ownerName, wantedRoom.roomNumber);
                    specifiedRoomWarnings.add(warn);
                    LOGGER.warning("指定部屋警告: " + warn);
                    continue;
                }

                List<FileProcessor.Room> holderRooms = holderName != null ? result.get(holderName) : null;
                int targetNum = extractRoomNumber(target.roomNumber);

                // 指定スタッフが手放す部屋を選ぶ
                FileProcessor.Room bestGive = null;
                long bestScore = Long.MAX_VALUE;
                for (FileProcessor.Room candidate : ownerRooms) {
                    if (!isSwappablePair(target, candidate)) continue;
                    if (isSpecifiedRoom(candidate)) continue;
                    long score = Math.abs(extractRoomNumber(candidate.roomNumber) - targetNum);
                    if (holderRooms == null) {
                        // 未割り当てへ戻すことになるため、連泊・必須清掃部屋は手放さない
                        if ("3".equals(candidate.roomStatus) || requiredRooms.contains(candidate.roomNumber)) continue;
                    } else {
                        if (isExcludedFor(holderName, candidate)) score += 1_000_000L;
                        if (!keepsMainTwinLimit(holderRooms, target, candidate)) score += 10_000_000L;
                    }
                    if (!keepsMainTwinLimit(ownerRooms, candidate, target)) score += 10_000_000L;
                    if (score < bestScore) {
                        bestScore = score;
                        bestGive = candidate;
                    }
                }

                if (bestGive == null) {
                    String warn = String.format(
                            "%s: 指定部屋 %s を割り当てられませんでした（%d階に入れ替えできる担当部屋がありません）",
                            ownerName, target.roomNumber, target.floor > 20 ? target.floor - 20 : target.floor);
                    specifiedRoomWarnings.add(warn);
                    LOGGER.warning("指定部屋警告: " + warn);
                    continue;
                }

                ownerRooms.remove(bestGive);
                ownerRooms.add(target);
                modifiedStaffNames.add(ownerName);
                if (holderRooms != null) {
                    holderRooms.remove(target);
                    holderRooms.add(bestGive);
                    modifiedStaffNames.add(holderName);
                    LOGGER.info(String.format("指定部屋: %s を %s へ割り当て（%s の %s と交換）",
                            target.roomNumber, ownerName, holderName, bestGive.roomNumber));
                } else {
                    availableRooms.remove(target);
                    availableRooms.add(bestGive);
                    LOGGER.info(String.format("指定部屋: 未割り当ての %s を %s へ割り当て（%s は未割り当てへ）",
                            target.roomNumber, ownerName, bestGive.roomNumber));
                }
            }
        }

        // 交換が発生したスタッフの部屋リストを再ソート（従来と同じソート規則を適用）
        for (AdaptiveRoomOptimizer.StaffAssignment assignment : assignments) {
            if (modifiedStaffNames.contains(assignment.staff.name)) {
                List<FileProcessor.Room> staffRooms = result.get(assignment.staff.name);
                if (staffRooms != null) {
                    sortAssignedRooms(assignment, staffRooms);
                }
            }
        }
    }

    /** ★★★本館ツイン統合: 部屋リストから本館の通常清掃ツイン（非ECO）のみ抽出 */
    private List<FileProcessor.Room> collectMainTwins(List<FileProcessor.Room> rooms) {
        List<FileProcessor.Room> twins = new ArrayList<>();
        for (FileProcessor.Room room : rooms) {
            if (isMainTwinRoom(room)) twins.add(room);
        }
        return twins;
    }

    /** ★★★本館ツイン統合: 本館の通常清掃ツイン（非ECO）判定 */
    private boolean isMainTwinRoom(FileProcessor.Room room) {
        String mapped = mapRoomType(room.roomType);
        return "本館".equals(room.building)
                && !room.isEco
                && ("T".equals(mapped) || "FD".equals(mapped));
    }
    /**
     * ★新規: 部屋番号から数値部分を抽出
     */
    private int extractRoomNumber(String roomNumber) {
        try {
            String numStr = roomNumber.replaceAll("[^0-9]", "");
            if (numStr.isEmpty()) return 0;
            return Integer.parseInt(numStr);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 部屋タイプのマッピング
     * FileProcessor.Roomの部屋タイプをAdaptiveRoomOptimizerの形式に変換
     */
    private String mapRoomType(String originalType) {
        switch (originalType.toUpperCase()) {
            case "S":
            case "NS":
            case "ANS":
            case "ABF":
            case "AKS":
            case "ZS":
                return "S";
            case "D":
            case "ND":
            case "AND":
            case "ZD":
                return "D";
            case "T":
            case "NT":
            case "ANT":
            case "ADT":
            case "ZT":
                return "T";
            case "FD":
            case "NFD":
                return "FD";
            default:
                return originalType;
        }
    }

    /**
     * 建物判定（本館/別館）
     */
    private boolean isMainBuilding(int floor) {
        return floor <= 10; // 10階以下は本館
    }

    /**
     * 建物判定（本館/別館）
     */
    private boolean isAnnexBuilding(int floor) {
        return floor > 10; // 11階以上は別館
    }

    /**
     * 近接する部屋のグループ化
     * 効率的な清掃ルートのために近接する部屋をグループ化
     */
    public List<List<FileProcessor.Room>> groupRoomsByProximity(List<FileProcessor.Room> rooms) {
        List<List<FileProcessor.Room>> groups = new ArrayList<>();

        // 階ごとにグループ化
        Map<Integer, List<FileProcessor.Room>> roomsByFloor = rooms.stream()
                .collect(Collectors.groupingBy(r -> r.floor));

        for (Map.Entry<Integer, List<FileProcessor.Room>> entry : roomsByFloor.entrySet()) {
            List<FileProcessor.Room> floorRooms = entry.getValue();

            // 部屋番号順にソート
            floorRooms.sort(Comparator.comparing(r -> r.roomNumber));

            // 連続する部屋をグループ化
            List<FileProcessor.Room> currentGroup = new ArrayList<>();
            String lastRoomNumber = "";

            for (FileProcessor.Room room : floorRooms) {
                if (currentGroup.isEmpty() || isAdjacentRoom(lastRoomNumber, room.roomNumber)) {
                    currentGroup.add(room);
                } else {
                    // 新しいグループを開始
                    if (!currentGroup.isEmpty()) {
                        groups.add(new ArrayList<>(currentGroup));
                    }
                    currentGroup.clear();
                    currentGroup.add(room);
                }
                lastRoomNumber = room.roomNumber;
            }

            // 最後のグループを追加
            if (!currentGroup.isEmpty()) {
                groups.add(currentGroup);
            }
        }

        return groups;
    }

    /**
     * 隣接する部屋かどうかの判定
     */
    private boolean isAdjacentRoom(String room1, String room2) {
        try {
            // 数字部分を抽出して比較
            String num1 = room1.replaceAll("[^0-9]", "");
            String num2 = room2.replaceAll("[^0-9]", "");

            if (num1.isEmpty() || num2.isEmpty()) return false;

            int n1 = Integer.parseInt(num1);
            int n2 = Integer.parseInt(num2);

            // 部屋番号の差が5以下であれば隣接とみなす
            return Math.abs(n2 - n1) <= 5;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * スタッフの移動距離を計算
     */
    public double calculateMovementDistance(List<FileProcessor.Room> rooms) {
        if (rooms.size() <= 1) return 0.0;

        double totalDistance = 0.0;
        FileProcessor.Room prevRoom = null;

        for (FileProcessor.Room room : rooms) {
            if (prevRoom != null) {
                totalDistance += calculateRoomDistance(prevRoom, room);
            }
            prevRoom = room;
        }

        return totalDistance;
    }

    /**
     * 2つの部屋間の距離を計算
     */
    private double calculateRoomDistance(FileProcessor.Room room1, FileProcessor.Room room2) {
        // 階が異なる場合は追加コスト
        if (room1.floor != room2.floor) {
            return 100.0 + Math.abs(room1.floor - room2.floor) * 20.0;
        }

        // 同じ階の場合は部屋番号の差で計算
        try {
            String num1 = room1.roomNumber.replaceAll("[^0-9]", "");
            String num2 = room2.roomNumber.replaceAll("[^0-9]", "");

            int n1 = Integer.parseInt(num1);
            int n2 = Integer.parseInt(num2);

            return Math.abs(n2 - n1) * 2.0; // 1部屋あたり2ポイントのコスト
        } catch (NumberFormatException e) {
            return 10.0; // デフォルト距離
        }
    }

    /**
     * 移動効率最適化
     * 担当部屋の順序を最適化して移動距離を最小化
     */
    public List<FileProcessor.Room> optimizeRoomOrder(List<FileProcessor.Room> rooms) {
        if (rooms.size() <= 2) return new ArrayList<>(rooms);

        // 簡単な最近隣法で最適化
        List<FileProcessor.Room> optimized = new ArrayList<>();
        Set<FileProcessor.Room> unvisited = new HashSet<>(rooms);

        // 開始点は最初の部屋
        FileProcessor.Room current = rooms.get(0);
        optimized.add(current);
        unvisited.remove(current);

        // 最近隣の部屋を順次選択
        while (!unvisited.isEmpty()) {
            FileProcessor.Room nearest = null;
            double minDistance = Double.MAX_VALUE;

            for (FileProcessor.Room candidate : unvisited) {
                double distance = calculateRoomDistance(current, candidate);
                if (distance < minDistance) {
                    minDistance = distance;
                    nearest = candidate;
                }
            }

            if (nearest != null) {
                optimized.add(nearest);
                unvisited.remove(nearest);
                current = nearest;
            } else {
                // 残りの部屋をそのまま追加
                optimized.addAll(unvisited);
                break;
            }
        }

        return optimized;
    }
}