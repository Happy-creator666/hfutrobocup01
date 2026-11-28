package hfutinvincible.tool.executor;

import adf.core.agent.action.Action;
import adf.core.agent.action.common.ActionMove;
import adf.core.agent.action.common.ActionRest;
import adf.core.agent.action.police.ActionClear;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.precompute.PrecomputeData;
import hfutinvincible.Tuple2;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.debug.DebugData;
import hfutinvincible.debug.Debugger;
import hfutinvincible.tool.*;
import hfutinvincible.tool.area.ToJts;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.StuckInfoTool;
import hfutinvincible.tool.mediator.PfMediator;
import hfutinvincible.tool.misc.HFUTGeometryTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.PathUtilTool;
import hfutinvincible.tool.path.SearchPathTool;
import hfutinvincible.tool.targetprovider.PfTargetProvider;
import org.apache.log4j.Logger;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.operation.buffer.BufferParameters;
import rescuecore2.misc.geometry.Vector2D;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.*;
import java.util.stream.Stream;

import static org.locationtech.jts.algorithm.Angle.angle;
import static org.locationtech.jts.algorithm.Angle.angleBetween;
import static org.locationtech.jts.algorithm.Angle.normalizePositive;

///////////////// Debugger Doc //////////////////
// 1. 蓝色箭头画出动作
// 2. 透明灰色区域为 checkPolygon
// 3. 红色×标出引导点
// 4. 红色箭头标出引导线
// 5. 红色×标出所有障碍点
/////////////////////////////////////////////////

@HfutTool
@AgentType({ PoliceForce.class })
public class PfExecutor implements LifeCycle {
    private static final GeometryFactory GF = new GeometryFactory();

    /** 前一个周期的引导点坐标（可能为空） */

    private Coordinate prevGuideCoord;

    /** 上一个周期是否在救人，如果是，则不应使用重复清理策略 */
    private boolean isPrevSaveHuman;
    private Area prevTarget;
    private double prevDistanceToGuideCoord;

    // 记录我连续有几个周期在清理障碍
    private int timeMeClear = 0;
    private final Map<EntityID, Integer> deferredTargets = new HashMap<>();
    private Route previousRoute;
    private Double previousScore;
    private int nextReviewCycle = -1;
    private int decisionCycle = -1;

    private enum TargetResult { SELECTED, NO_ACTION, DEFERRED }

    private record Route(List<Area> areas, int searchedAt, long revision) {}
    private record Guide(Coordinate point, Vector2D direction, Coordinate obstacleVertex) {}

    static final class RouteBudget {
        private int remainingSearches;
        private final int maxExpansions;
        private final long thinkDeadline;
        private long remainingNanos;

        RouteBudget(int maxSearches, int maxExpansions, long thinkDeadline, long searchNanos) {
            this.remainingSearches = maxSearches;
            this.maxExpansions = maxExpansions;
            this.thinkDeadline = thinkDeadline;
            this.remainingNanos = searchNanos;
        }

        boolean hasTime() {
            return remainingNanos > 0 && System.nanoTime() < thinkDeadline;
        }

        boolean trySearch() {
            if (remainingSearches <= 0 || !hasTime()) return false;
            remainingSearches--;
            return true;
        }
    }

    private final class Scene {
        private final Area here = humanPositionTool.getMyPositionArea();
        private final Coordinate position = new CoordinateXY(agentInfo.getX(), agentInfo.getY());
        private final Set<EntityID> observed = worldInfo.getChanged().getChangedEntities();
        private final List<Human> stuck = stuckInfoTool.getStuckHumanIds(OptionsTool.IGNORE_STUCK_HUMAN_AFTER)
                .filter(observed::contains)
                .map(worldInfo::getEntity)
                .filter(Human.class::isInstance)
                .map(Human.class::cast)
                .filter(human -> !(human instanceof PoliceForce) && human.isXDefined() && human.isYDefined()
                        && (!human.isHPDefined() || human.getHP() > 0))
                .toList();
        private Geometry blockades;

        private Geometry blockades() {
            if (blockades == null) {
                Geometry[] visibleBlockades = observed.stream()
                        .map(areaPassableTool::getBlockadePolygonOf)
                        .filter(Objects::nonNull)
                        .toArray(Geometry[]::new);
                blockades = GF.createGeometryCollection(visibleBlockades).union();
            }
            return blockades;
        }
    }

    @Autowired
    Logger logger;

    @Autowired
    AgentInfo agentInfo;
    @Autowired
    WorldInfo worldInfo;
    @Autowired
    ScenarioInfo scenarioInfo;

    // Tools
    @Autowired
    SearchPathTool searchPathTool;
    @Autowired
    StuckInfoTool stuckInfoTool;
    @Autowired
    HumanPositionTool humanPositionTool;
    @Autowired
    AreaPassableTool areaPassableTool;
    @Autowired
    PathUtilTool pathUtilTool;
    @Autowired
    PfTargetProvider targetProvider;
    @Autowired
    PfMediator pfMediator;
    @Autowired
    UnavailableTargetTool unavailableTargetTool;
    private final Params params = new Params(getClass().getSimpleName());

    @Override
    public void resume(PrecomputeData precomputeData) {
        // 参数更改时，重新计算目标排序与得分，并且更新调试器
        params.registerParamsChangedListener(() -> {
            DebugData debugData = Debugger.getDebugData(agentInfo);
            if (debugData == null) return;
            if (!debugData.calcTargetOrNot) return;
            logger.info("params modified, recalculate sortedTargetsAndScores");
            debugData.sortedTargetsAndScores = targetProvider.getSortedCandidatesAndScores();
            logger.debug("newSortedTargetsAndScores=" + debugData.sortedTargetsAndScores);
            Debugger.registerOrRefreshAgent(worldInfo, agentInfo, scenarioInfo);
        });
    }

    @Override
    @After({"AgentRestTool", "PfStuckEscapeTool"})
    public void calc(CalcContext context) {
        int now = agentInfo.getTime();
        if (now < scenarioInfo.getKernelAgentsIgnoreuntil()) return;
        decisionCycle = now;
        context.clear();
        deferredTargets.values().removeIf(until -> until <= now);
        Debugger.withDebugData(agentInfo, debugData -> {
            debugData.calcTargetOrNot = false;
            debugData.targetPath = null;
            debugData.guideCoord = null;
            debugData.guideVector = null;
        });
        Scene scene = new Scene();
        if (rescueNearby(scene, context)) {
            resetTask();
            isPrevSaveHuman = true;
            return;
        }
        int thinkLimit = scenarioInfo.getRawConfig().getIntValue("kernel.agents.think-time", 1000);
        long remainingMillis = Math.max(0, thinkLimit - agentInfo.getThinkTimeMillis() - 5);
        RouteBudget budget = new RouteBudget(
                Math.max(1, params.getInt("maxRouteSearchesPerCycle", 6)),
                Math.max(1, params.getInt("maxRouteExpansions", 6000)),
                System.nanoTime() + remainingMillis * 1_000_000L,
                Math.max(1, params.getInt("routePlanningMillis", 60)) * 1_000_000L);

        Area prior = prevTarget;
        boolean holdPrior = prior != null && now < nextReviewCycle;
        if (holdPrior && canTry(prior) && chooseTarget(scene, prior, previousScore, budget, context)) {
            return;
        }
        var sortedTargetsAndScores = targetProvider.getSortedCandidatesAndScores();
        Debugger.withDebugData(agentInfo, debugData -> {
            debugData.sortedTargetsAndScores = sortedTargetsAndScores;
            debugData.calcTargetOrNot = true;
        });
        for (var candidate : sortedTargetsAndScores) {
            if (!budget.hasTime() || budget.remainingSearches == 0) break;
            Area target = candidate.e0;
            if (candidate.e1 < 0 || (holdPrior && target.equals(prior)) || !canTry(target)) continue;
            if (chooseTarget(scene, target, candidate.e1, budget, context)) {
                nextReviewCycle = now + 3;
                return;
            }
        }
        resetTask();
    }

    private boolean canTry(Area target) {
        return !deferredTargets.containsKey(target.getID())
                && !unavailableTargetTool.isUnavailable(target.getID(), UnavailableType.pfNoAction)
                && pfMediator.isAllowed(target);
    }

    private boolean chooseTarget(Scene scene, Area target, Double score, RouteBudget budget, CalcContext context) {
        TargetResult result = tryTarget(scene, target, budget, context);
        if (result == TargetResult.SELECTED) {
            context.setResultTarget(target);
            context.setResultScore(score);
            prevTarget = target;
            previousScore = score;
            isPrevSaveHuman = false;
            return true;
        }
        context.clear();
        if (result == TargetResult.NO_ACTION) {
            unavailableTargetTool.setUnavailableAndWait(
                    target.getID(), UnavailableType.pfNoAction, params.getInt("waitAll"), true);
        }
        return false;
    }

    @Override
    public void afterCalc(CalcContext context) {
        // Rest or escape can finish the turn before this tool gets its turn.
        if (decisionCycle != agentInfo.getTime() || context.getResultAction() instanceof ActionRest) resetTask();
    }

    private void resetTask() {
        prevTarget = null;
        previousRoute = null;
        previousScore = null;
        nextReviewCycle = -1;
        resetGuide();
        isPrevSaveHuman = false;
    }

    private void resetGuide() {
        prevGuideCoord = null;
        prevDistanceToGuideCoord = 0;
        timeMeClear = 0;
    }

    private boolean rescueNearby(Scene scene, CalcContext context) {
        if (scene.stuck.isEmpty()) return false;
        List<Human> close = scene.stuck.stream()
                .filter(human -> scene.position.distance(new CoordinateXY(human.getX(), human.getY()))
                        < OptionsTool.REPAIR_REACHABLE_THRESHOLD)
                .toList();
        if (!close.isEmpty()) {
            Human closest = closestHuman(scene.position, close);
            double angle = normalizePositive(Math.atan2(
                    closest.getY() - scene.position.y, closest.getX() - scene.position.x));
            context.setResultAction(getActionToRescueStuckHumanWithinMyRepairDistance(
                    scene.position, close, angle, scene.blockades()));
            Area affectedArea = humanPositionTool.getPositionArea(closest.getID());
            context.setResultTarget(affectedArea == null ? scene.here : affectedArea);
            return true;
        }
        List<Human> sameArea = scene.stuck.stream()
                .filter(human -> scene.here.getID().equals(humanPositionTool.getPositionAreaId(human.getID())))
                .toList();
        if (sameArea.isEmpty()) return false;
        Human closest = closestHuman(scene.position, sameArea);
        Action action = getActionToApproachStuckHuman(scene.here, scene.position, closest, scene.blockades());
        context.setResultAction(action);
        context.setResultTarget(scene.here);
        if (action instanceof ActionMove move) context.setTargetPath(move.getPath());
        return true;
    }

    private static Human closestHuman(Coordinate position, List<Human> humans) {
        return humans.stream()
                .min(Comparator.<Human>comparingDouble(human ->
                        Math.hypot(human.getX() - position.x, human.getY() - position.y))
                        .thenComparingInt(human -> human.getID().getValue()))
                .orElseThrow();
    }

    @Nonnull
    private Geometry getCheckPolygon(
            final @Nonnull Geometry areaPolygon,
            final @Nonnull LineSegment checkLine,
            final double offset) {

        LineString ls = GF.createLineString(new Coordinate[] { checkLine.p0, checkLine.p1 });
        Geometry rawCheckPolygon = ls.buffer(offset, 1, BufferParameters.CAP_FLAT);

        // 计算裁剪后的检测区域
        Geometry croppedCheckPolygon;
        try {
            croppedCheckPolygon = rawCheckPolygon.intersection(areaPolygon);
        } catch (TopologyException e) { // 如果出现 TopologyException，则修复后再次尝试
            croppedCheckPolygon = rawCheckPolygon.intersection(GeometryFixer.fix(areaPolygon));
        }
        return croppedCheckPolygon;
    }

    @Nullable
    private Guide getGuide(
            final @Nonnull Area area,
            final @Nonnull Coordinate meCoord,
            final @Nonnull LineSegment checkLine,
            final @Nullable Geometry blockadePolygon) {

        if (blockadePolygon == null || blockadePolygon.isEmpty())
            return null;

        Geometry _blockadePolygon = blockadePolygon.buffer(20, 1);
        Geometry areaPolygon = ToJts.fromRcrsArea(area);

        // 防止因为检测多边形过大导致警察在一条不需要清理的路径上清理，浪费警力
        int shrink = 0;// 检查多边形的缩小值
        Geometry intersectedBlockades = null;
        Geometry checkPolygon = null;
        while (true) {
            checkPolygon = getCheckPolygon(areaPolygon, checkLine, OptionsTool.PF_CHECK_RADIUS - shrink);

            try {
                intersectedBlockades = _blockadePolygon.intersection(checkPolygon);
            } catch (TopologyException e) {
                Geometry checkPolygonFixed = GeometryFixer.fix(checkPolygon);
                Geometry blockadePolygonFixed = GeometryFixer.fix(_blockadePolygon);
                intersectedBlockades = blockadePolygonFixed.intersection(checkPolygonFixed);
            }
            double ratio = intersectedBlockades.getArea() / checkPolygon.getArea();// 检查多边形内障碍占比
            logger.debug("ratio=" + ratio);
            if (ratio > 0.05) { //如果障碍占比较大,跳出循环
                break;
            }
            // 如果没有障碍，检测下一块
            if (intersectedBlockades.isEmpty()) {
                logger.debug("no intersectedBlockades found");
                return null;
            }
            // 如果障碍占比较小，缩小检查多边形宽度，直到检查多边形宽度小于警察半径
            shrink += 20;
            if (OptionsTool.PF_CHECK_RADIUS - shrink <= OptionsTool.AGENT_RADIUS) {
                break;
            }
            logger.info("shrink success"+shrink);
        }

        // 在我检测范围内所有障碍物顶点
        Coordinate[] blockadeCoordinates = intersectedBlockades.getCoordinates();
        // 找出离我最 “近” 的一个障碍物顶点作为 guideCoord
        Coordinate guideCoord = null;
        Coordinate blockadeVertex = null;
        double minProjFactor = Double.MAX_VALUE;
        double meProjFactor = checkLine.projectionFactor(meCoord);
        boolean allBack = true;
        for (Coordinate c : blockadeCoordinates) {
            double projFactor = checkLine.projectionFactor(c);
            if (projFactor > meProjFactor // 忽略我身后的障碍点
                    && projFactor < minProjFactor) {
                allBack = false;
                guideCoord = checkLine.project(c);
                minProjFactor = projFactor;

                blockadeVertex = c;
            }
        }
        // 如果障碍物全在身后，则检测下一块
        if (allBack)
            return null;

        // 找到了 guideCoord，计算 guideVector
        double dx = checkLine.p1.x - checkLine.p0.x;
        double dy = checkLine.p1.y - checkLine.p0.y;
        Vector2D guideVector = new Vector2D(dx, dy)
                .normalised()
                .scale(OptionsTool.REPAIR_DISTANCE);

        return new Guide(guideCoord, guideVector, blockadeVertex);
    }

    @Nonnull
    private Stream<Tuple2<Double, Double>> cleanAngleRange(
            final @Nonnull Coordinate meCoord,
            final @Nonnull Coordinate targetCoord) {
        Coordinate c2 = new CoordinateXY((meCoord.x + targetCoord.x) / 2.0, (meCoord.y + targetCoord.y) / 2.0);
        double r2 = meCoord.distance(targetCoord) / 2.0;
        List<Coordinate> intersections = HFUTGeometryTool.circleIntersection(
                meCoord, c2, OptionsTool.REPAIR_RADIUS, r2);

        double angle1, angle2;
        double angleMid = normalizePositive(angle(meCoord, targetCoord));

        // 如果找不到两个交点，说明我到目标的距离小于清理半径，正面任何方向都能清理到
        if (intersections.size() != 2) {
            angle1 = normalizePositive(angleMid - Math.PI / 2. + Math.PI / 50.); // TODO 3.0 会不会更好
            angle2 = normalizePositive(angleMid + Math.PI / 2. - Math.PI / 50.);
        } else {
            Coordinate i1 = intersections.get(0);
            Coordinate i2 = intersections.get(1);

            angle1 = normalizePositive(angle(i1, targetCoord));
            angle2 = normalizePositive(angle(i2, targetCoord));
        }

        return splitRange(angle1, angle2);
    }

    /**
     * 如果 angle1-angle2 跨过了 0度 / 360度，则将其划分为两个角
     *
     * @apiNote [30, 350] => [0, 30] + [350, 360]
     *          <br>
     *          [350, 20] => [0, 20] + [350, 360]
     *          <br>
     *          [90, 210] => (不划分)
     */
    private Stream<Tuple2<Double, Double>> splitRange(
            final double angle1,
            final double angle2) {
        if (HFUTGeometryTool.isBetween(angle1, angle2, 0.)) {
            if (angle1 < angle2)
                return Stream.of(
                        Tuple2.of(0., angle1),
                        Tuple2.of(angle2, Math.PI * 2.));
            else
                return Stream.of( //// resolve
                        Tuple2.of(0., angle2),
                        Tuple2.of(angle1, Math.PI * 2.));
        } else {
            if (angle1 < angle2)
                return Stream.of(Tuple2.of(angle1, angle2));
            else
                return Stream.of(Tuple2.of(angle2, angle1));
        }
    }

    /**
     * 指定的在我清理范围内的人，计算出一个动作去救他们
     *
     * @param myCoord        我的坐标
     * @param humansToRescue 在我清理范围内的要救的人
     * @param pathAngle      路径的角度，计算出的清理角度将尽可能和此角度接近
     */
    @Nonnull
    private ActionClear getActionToRescueStuckHumanWithinMyRepairDistance(
            final @Nonnull Coordinate myCoord,
            final @Nonnull List<Human> humansToRescue,
            final double pathAngle,
            final @Nonnull Geometry blockadePolygon) {
        // 获得所有事件
        List<Tuple2<Double, Boolean>> events = humansToRescue.stream()
                .map(human -> new Coordinate(human.getX(), human.getY()))
                .flatMap(humanCoord -> cleanAngleRange(myCoord, humanCoord))
                .flatMap(pair -> Stream.of(
                        Tuple2.of(pair.e0, true),
                        Tuple2.of(pair.e1, false)))
                .sorted(Comparator.comparingDouble(t -> t.e0)) // 按角度排序
                .toList();

        int[] cntArr = new int[events.size()];
        int cnt = 0;
        for (int j = 0; j < events.size(); j++) {
            Tuple2<Double, Boolean> event = events.get(j);
            if (event.e1)
                cntArr[j] = ++cnt; // 一个 Human 进入清理范围
            else
                cntArr[j] = --cnt; // 一个 Human 超出清理范围
        }
        // 找出第几个 event 所在角度能覆盖最多的清理范围
        int maxCount = Integer.MIN_VALUE;
        for (int curCount : cntArr) {
            if (curCount > maxCount)
                maxCount = curCount;
        }

        // 计算所有候选清理角度（以 PI / 16. 为间距采样）
        // MiscLayer pfActionLayer = HFUTDebugger.getMiscLayerOf(agentInfo,
        // PfActionLayer.class);
        boolean isPathAngleCandidate = false; // 路径倾角是否可做为候选
        List<Double> candidateCleanAngles = new ArrayList<>();
        for (int j = 0; j < cntArr.length; j++) {
            if (cntArr[j] == maxCount) {
                double fromAngle = events.get(j).e0;
                double toAngle = events.get(j + 1).e0;
                // if (pfActionLayer != null)
                // pfActionLayer.addArc(myCoord.x, myCoord.y, fromAngle, toAngle,
                // OptionsTool.T_BLUE);
                if (HFUTGeometryTool.isBetween(fromAngle, toAngle, pathAngle))
                    isPathAngleCandidate = true;
                candidateCleanAngles.addAll(sampleCleanAngle(fromAngle, toAngle, Math.PI / 16.));
            }
        }

        // 先看看 path angle 是不是一个合适的选择（能清理到障碍）
        if (isPathAngleCandidate) {
            Vector2D cleanVector = new Vector2D(Math.cos(pathAngle), Math.sin(pathAngle))
                    .normalised()
                    .scale(OptionsTool.REPAIR_DISTANCE);
            Coordinate endCoord = new CoordinateXY(myCoord.x + cleanVector.getX(), myCoord.y + cleanVector.getY());
            Coordinate firstStuckCoord = areaPassableTool.getFirstStuckCoord(myCoord, endCoord, blockadePolygon);
            if (firstStuckCoord != null
                    && myCoord.distance(firstStuckCoord) < OptionsTool.REPAIR_DISTANCE * 0.8)
                return new ActionClear(agentInfo, cleanVector);
        }

        logger.info(candidateCleanAngles);

        // 否则选择第一个卡住我的点距离我最近的一个清理方向
        Vector2D cleanVector = candidateCleanAngles.stream()
                .map(angle -> new Vector2D(Math.cos(angle), Math.sin(angle))
                        .normalised()
                        .scale(OptionsTool.REPAIR_DISTANCE))
                .min(Comparator.comparingDouble(vec -> {
                    Coordinate endCord = new CoordinateXY(myCoord.x + vec.getX(), myCoord.y + vec.getY());
                    Coordinate firstStuckCoord = areaPassableTool.getFirstStuckCoord(myCoord, endCord, blockadePolygon);
                    // if (pfActionLayer != null && firstStuckCoord != null)
                    // pfActionLayer.addPointCross(
                    // (int) firstStuckCoord.x, (int) firstStuckCoord.y, OptionsTool.T_BLACK, 200);
                    return firstStuckCoord == null
                            ? Double.MAX_VALUE
                            : myCoord.distance(firstStuckCoord);
                }))
                .orElseThrow();

        return new ActionClear(agentInfo, cleanVector);
    }

    /**
     * 根据指定的出发角度和目标角度，按指定间隔采样
     *
     * @param fromAngle 出发角度
     * @param toAngle   目标角度
     * @param delta     采样间隔
     * @apiNote 出发角度必须小于目标角度。<br>
     *          例子： fromAngle=0, toAngle=40, delta = 7 => [0, 7, 14, 21, 28, 35, 40]
     */
    @Nonnull
    private List<Double> sampleCleanAngle(double fromAngle, double toAngle, double delta) {
        List<Double> samples = new ArrayList<>();
        for (double i = fromAngle; i < toAngle; i += delta)
            samples.add(i);
        samples.add(toAngle);
        return samples;
    }

    /**
     * 指定和我同一个 area，但不在我清理范围内的人，计算出一个动作移动到他们附近
     *
     * @param humansToRescue 和我同一个 area，但不在我清理范围内的人
     * @implNote 目前是直接选一个人，然后移动到他旁边。
     */
    @Nonnull
    private Action getActionToApproachStuckHuman(
            final @Nonnull Area myPosArea,
            final @Nonnull Coordinate myCoord,
            final @Nonnull Human closestHuman,
            final @Nonnull Geometry blockadePolygon) {
        Coordinate closestHumanCoord = new CoordinateXY(closestHuman.getX(), closestHuman.getY());
        Coordinate firstStuckCoord = areaPassableTool.getFirstStuckCoord(myCoord, closestHumanCoord, blockadePolygon);
        if (firstStuckCoord != null) { // 无法移动到 closestHuman
            logger.info("I cannot move to closestHuman " + closestHuman + ", coord=" + closestHumanCoord);
            double distanceToFirstStuckCoord = firstStuckCoord.distance(myCoord);
            logger.debug("distanceToFirstStuckCoord=" + distanceToFirstStuckCoord + ", REPAIR_DISTANCE="
                    + OptionsTool.REPAIR_DISTANCE);
            if (distanceToFirstStuckCoord < 1.0) {
                logger.info("firstStuckCoord is very close to me, clear to stuck human directly");
                double dx = closestHumanCoord.x - myCoord.x;
                double dy = closestHumanCoord.y - myCoord.y;
                Vector2D cleanVector = new Vector2D(dx, dy)
                        .normalised()
                        .scale(OptionsTool.REPAIR_DISTANCE);
                return new ActionClear(agentInfo, cleanVector);
            } else if (distanceToFirstStuckCoord < OptionsTool.REPAIR_DISTANCE * 0.6) { // 第一个卡住我的点在我的清理范围内
                logger.info("firstStuckCoord is within my clear distance, clear to it");
                double dx = firstStuckCoord.x - myCoord.x;
                double dy = firstStuckCoord.y - myCoord.y;
                Vector2D cleanVector = new Vector2D(dx, dy)
                        .normalised()
                        .scale(OptionsTool.REPAIR_DISTANCE);
                return new ActionClear(agentInfo, cleanVector);
            } else { // 第一个卡住我的点不在清理范围内，则移动过去
                logger.info("firstStuckCoord is out of my clear distance, move to get closer");
                return new ActionMove(List.of(myPosArea.getID()), (int) firstStuckCoord.getX(),
                        (int) firstStuckCoord.getY());
            }
        }
        // 否则可以直接移动到 closestHuman
        return new ActionMove(List.of(myPosArea.getID()), closestHuman.getX(), closestHuman.getY());
    }

    private TargetResult tryTarget(Scene scene, Area target, RouteBudget budget, CalcContext context) {
        int now = agentInfo.getTime();
        long revision = areaPassableTool.getCostRevision();
        Route route = remainingRoute(scene.here, target, now, revision);
        if (route == null) {
            if (!budget.trySearch()) return TargetResult.DEFERRED;
            long started = System.nanoTime();
            long deadline = Math.min(budget.thinkDeadline, started + budget.remainingNanos);
            Path path = searchPathTool.setFromAndTo(scene.here, target).ignoreBlockades()
                    .calc(budget.maxExpansions, deadline).getAreaPath();
            budget.remainingNanos -= System.nanoTime() - started;
            if (searchPathTool.isBudgetExceeded()) {
                deferredTargets.put(target.getID(), now + 2);
                return TargetResult.DEFERRED;
            }
            if (path == null || path.isEmpty()) return TargetResult.NO_ACTION;
            route = new Route(List.copyOf(path.getRoadList()), now, revision);
        }
        List<Area> areas = route.areas();
        List<HFUTEdge> edges = getCleanEdges(scene.here, areas);
        if (edges == null) return TargetResult.NO_ACTION;
        if (!target.equals(prevTarget)) resetGuide();
        getAction(scene, target, areas, edges, context);
        if (context.getResultAction() == null) return TargetResult.NO_ACTION;
        previousRoute = route;
        Debugger.withDebugData(agentInfo, debugData -> debugData.targetPath = areas);
        return TargetResult.SELECTED;
    }

    @Nullable
    private Route remainingRoute(Area here, Area target, int now, long revision) {
        if (previousRoute == null || !target.equals(prevTarget) || previousRoute.revision() != revision
                || now - previousRoute.searchedAt() > params.getInt("routeReuseSteps", 3)) return null;
        List<Area> areas = previousRoute.areas();
        int index = areas.lastIndexOf(here);
        if (index < 0) return null;
        if (index == 0) return previousRoute;
        return new Route(List.copyOf(areas.subList(index, areas.size())), previousRoute.searchedAt(), revision);
    }

    /** Build one check line per area using an entry and an exit edge. */
    @Nullable
    private List<HFUTEdge> getCleanEdges(Area myPosArea, List<Area> areaPath) {
        LinkedList<HFUTEdge> edgePath = pathUtilTool.areaPath2edgePath(areaPath);

        // 尝试找出我经过的前一个 area，以得到准确的出发边信息
        EntityID prevPosAreaId = null;
        for (int i = 1; i <= 10; i++) {
            Action a = agentInfo.getExecutedAction(-i);
            if (a instanceof ActionMove am) {
                List<EntityID> movePath = am.getPath();
                int meIndex = movePath.indexOf(myPosArea.getID());
                if (meIndex > 0) {
                    prevPosAreaId = movePath.get(meIndex - 1);
                    break;
                }
            }
        }
        Area prevHintArea = null;
        if (prevPosAreaId != null && worldInfo.getEntity(prevPosAreaId) instanceof Area previous
                && !areaPath.contains(previous) && myPosArea.getEdgeTo(prevPosAreaId) != null) {
            prevHintArea = previous;
        }

        // 如果目标 area 不是 builiding，但是和一个 building 相邻，则目标应该为此 building
        // 以此计算得到准确的目标边信息
        Area lastArea = areaPath.get(areaPath.size() - 1);
        Area lastHintArea = null;
        if (!(lastArea instanceof Building)) {
            for (EntityID neighborId : lastArea.getNeighbours()) {
                StandardEntity neighborEntity = worldInfo.getEntity(neighborId);
                if (neighborEntity instanceof Building building) {
                    lastHintArea = building; // 更新 endArea
                    break;
                }
            }
        }

        // 找到了满足要求 area，据其计算出出发边
        if (prevHintArea != null) {
            Edge fromEdge = prevHintArea.getEdgeTo(myPosArea.getID());
            if (fromEdge == null)
                return null;
            edgePath.addFirst(new HFUTEdge(fromEdge));
        } else {
            if (!edgePath.isEmpty()) { // 否则直接用 getOppositeEdge 计算出出发边
                HFUTEdge firstEdge = edgePath.getFirst();
                Edge fromEdge = HFUTGeometryTool.getOppositeEdge(myPosArea, firstEdge.getEdge());
                if (fromEdge == null)
                    return null;
                edgePath.addFirst(new HFUTEdge(fromEdge));
            }
        }

        // 找到了满足要求 area，据其计算出目标边
        if (lastHintArea != null) {
            Edge toEdge = lastArea.getEdgeTo(lastHintArea.getID());
            if (toEdge == null)
                return null;
            edgePath.addLast(new HFUTEdge(toEdge));
        } else {
            if (!edgePath.isEmpty()) { // 否则直接用 getOppositeEdge 计算目标边
                HFUTEdge lastEdge = edgePath.getLast();
                Edge toEdge = HFUTGeometryTool.getOppositeEdge(lastArea, lastEdge.getEdge());
                if (toEdge == null)
                    return null;
                edgePath.addLast(new HFUTEdge(toEdge));
            }
        }

        // areaPath 中只有一个 area，导致 edgePath 中没有 edge
        // 而且也没法通过 hintArea 推断出出发边或目标边
        if (edgePath.isEmpty()) {
            List<HFUTEdge> hfutEdges = areaPassableTool.getHfutEdgesOf(myPosArea.getID());
            if (hfutEdges == null || hfutEdges.size() < 2) // 没有足够的边
                return null;
            // 选第一条边为出发边，使用 getOppositeEdge 推断对边
            HFUTEdge edge = hfutEdges.get(0);
            Edge otherEdge = HFUTGeometryTool.getOppositeEdge(myPosArea, edge.getEdge());
            if (otherEdge == null)
                return null;
            edgePath.addFirst(edge);
            edgePath.addFirst(new HFUTEdge(otherEdge));
        }
        // areaPath 中只有一个 area，导致 edgePath 中没有 edge
        // 但是已经通过 hintArea 推断出了一条边，则用 getOppositeEdge 计算另一条边
        else if (edgePath.size() == areaPath.size()) {
            HFUTEdge edge = edgePath.getFirst();
            Edge otherEdge = HFUTGeometryTool.getOppositeEdge(myPosArea, edge.getEdge());
            if (otherEdge == null)
                return null;
            if (prevHintArea != null) // 猜出来的是出发边
                edgePath.addLast(new HFUTEdge(otherEdge));
            else
                edgePath.addFirst(new HFUTEdge(otherEdge)); // 猜出来的是目标边
        }

        return List.copyOf(edgePath);
    }

    private void getAction(Scene scene, Area targetArea, List<Area> areaPath, List<HFUTEdge> edgePath,
                           CalcContext context) {
        Area myPosArea = scene.here;
        Coordinate myCoord = scene.position;
        List<EntityID> areaIdPath = areaPath.stream().map(Area::getID).toList();
        Area guideArea = null;
        Guide guide = null;
        double totalCheckLength = 0.0;
        Coordinate start = HFUTGeometryTool.getMidPointCoordinate(edgePath.get(0));
        int i;
        for (i = 0; i < areaPath.size(); i++) {
            Area area = areaPath.get(i);
            if (totalCheckLength > OptionsTool.MOVING_DISTANCE + OptionsTool.LOOKING_AHEAD_DISTANCE
                    || !scene.observed.contains(area.getID())) break;
            Coordinate end = HFUTGeometryTool.getMidPointCoordinate(edgePath.get(i + 1));
            LineSegment checkLine = new LineSegment(start, end);
            start = end;
            totalCheckLength += checkLine.getLength();
            guide = getGuide(area, myCoord, checkLine, areaPassableTool.getBlockadePolygonOf(area.getID()));
            if (guide != null) {
                guideArea = area;
                break;
            }
        }

        // 没有找到引导点
        if (guide == null) {
            // 如果清理路径所有 area 都被检查一遍，也没找到引导点，则在我看来这条路已经清理干净了
            boolean isCleanedFromMyPerspect = i == areaPath.size();
            // 清理路径上，第几个 area 开始有人被卡
            int firstStuckHumanIndex = Integer.MAX_VALUE;
            Human firstStuckHuman = null;
            for (Human stuckHuman : scene.stuck) {
                EntityID stuckHumanId = stuckHuman.getID();
                EntityID humanPosAreaId = humanPositionTool.getPositionAreaId(stuckHumanId);
                if (humanPosAreaId == null)
                    continue;
                int stuckHumanIndex = areaIdPath.indexOf(humanPosAreaId);
                if (stuckHumanIndex == -1)
                    continue;
                if (stuckHumanIndex < firstStuckHumanIndex) {
                    firstStuckHumanIndex = stuckHumanIndex;
                    firstStuckHuman = stuckHuman;
                }
            }
            if (isCleanedFromMyPerspect // 如果我认为已经清理干净了
                    && params.getBoolean("earlyStopEnabled") // 启用早停策略
                    && firstStuckHuman == null) { // 清理路径上没有要救的人
                logger.info("Path " + areaIdPath + " is cleaned!");
                return;
            } else { // 否则向目标移动
                if (targetArea.equals(myPosArea)) // 已经到了目标 area
                    return;
                // 计算移动路径，根据第一个被卡的人所在位置做裁剪，保证不会跑过头，错过被卡住的人
                List<EntityID> movePath;
                if (firstStuckHuman == null)
                    movePath = areaIdPath;
                else
                    movePath = areaIdPath.subList(0, Math.min(firstStuckHumanIndex + 1, areaIdPath.size()));
                // 判断我能否移动到目标
                // 找出我当前 area 和下一个 area 的邻接边，检测我当前所在位置和这条边的中点的连线是否和障碍物有交点
                // if (movePath.size() == 1) // IMPOSSIBLE BRANCH
                // return;
                // Edge e = myPosArea.getEdgeTo(movePath.get(1));
                // if (e == null) // IMPOSSIBLE BRANCH
                // return;
                HFUTEdge e = edgePath.get(1);
                Coordinate checkCoord = HFUTGeometryTool.getMidPointCoordinate(e);
                Coordinate firstStuckCoord = areaPassableTool.getFirstStuckCoord(myCoord, checkCoord, scene.blockades());
                if (firstStuckCoord == null) { // 没有交点，认为可以移动过去
                    logger.info("Move to targetArea " + targetArea + " directly, uncroppedPath=" + areaIdPath);
                    ActionMove resultAction = firstStuckHuman == null
                            ? new ActionMove(movePath)
                            : new ActionMove(movePath, firstStuckHuman.getX(), firstStuckHuman.getY());
                    context.setResultAction(resultAction);
                    context.setTargetPath(resultAction.getPath());
                    return;
                }
                // 第一个卡住我的点在我的清理范围内
                double distanceToFirstStuckCoord = myCoord.distance(firstStuckCoord);
                if (distanceToFirstStuckCoord < 1.0) {
                    double dx = checkCoord.x - myCoord.x;
                    double dy = checkCoord.y - myCoord.y;
                    Vector2D cleanVector = new Vector2D(dx, dy)
                            .normalised()
                            .scale(OptionsTool.REPAIR_DISTANCE);
                    logger.info(
                            "firstStuckCoord is within my repair distance. But too close to me. Clean to checkCoord directly!");
                    Action resultAction = new ActionClear(agentInfo, cleanVector);
                    context.setResultAction(resultAction);
                    return;
                } else if (distanceToFirstStuckCoord < OptionsTool.REPAIR_DISTANCE * 0.6) {
                    double dx = firstStuckCoord.x - myCoord.x;
                    double dy = firstStuckCoord.y - myCoord.y;
                    Vector2D cleanVector = new Vector2D(dx, dy)
                            .normalised()
                            .scale(OptionsTool.REPAIR_DISTANCE);
                    logger.info("firstStuckCoord is within my repair distance. Clean to firstStuckCoord directly!");
                    Action resultAction = new ActionClear(agentInfo, cleanVector);
                    context.setResultAction(resultAction);
                    return;
                } else { // 否则，先尝试更接近 firstStuckCoord 一些
                    logger.info("GuideCoord is out of my repair distance.");
                    List<EntityID> targetPath = List.of(myPosArea.getID());
                    Action resultAction = new ActionMove(targetPath, (int) firstStuckCoord.getX(),
                            (int) firstStuckCoord.getY());
                    context.setResultAction(resultAction);
                    context.setTargetPath(targetPath);
                    return;
                }
            }
        }

        Coordinate guideCoord = guide.point();
        Vector2D guideVector = guide.direction();
        Coordinate blockadeVertex = guide.obstacleVertex();

        // 找到了引导点
        // 前几个周期已经清理了前方大部分障碍物，但是刚好在检测多边形靠近智能体的两边还是存在障碍物时，这个引导点还是距离之前的引导点不会改变太多，导致一直在这个引导点清理障碍
        //----------------------------------------------------Debug--------------------------------------------------------------//
        Coordinate guideCoordDebug = guideCoord;
        Vector2D guideVectorDebug = guideVector;
        Debugger.withDebugData(agentInfo,debugData -> {
            debugData.guideCoord = guideCoordDebug;
            debugData.guideVector = guideVectorDebug;
        });
        //------------------------------------------------------------------------------------------------------------------------//
        boolean wasClearing = agentInfo.getExecutedAction(-1) instanceof ActionClear;
        if (!wasClearing) timeMeClear = 0;
        // 在找寻这个引导点时，若上一周期已经在这个引导点相近处清理过,那么使用接触清理，目标障碍物为距离guideBlokageCoord最近的障碍(或者直接选取这个障碍物定点作为引导点，而不是在其在checkLine上的投影，但可能该智能体无法准确到达该点，而停留原地)
        // TODO 这时的判断条件需要考虑,而且警察在这种情况时，可能已经在原地待过好几个周期，可能在接触清理进行一半时，触发警察的避障策略，这个是否要改
        logger.info("timeMeClear: " + timeMeClear);
        if (timeMeClear >= 3) {
            logger.info("开始接触清理···");
            Blockade nearestBlockade = null;
            double minDistance = Double.MAX_VALUE;

            // Contact clear is only valid when the blockade's edge is within repair range.
            Point myPoint = GF.createPoint(myCoord);
            Point guidePoint = GF.createPoint(blockadeVertex);
            for (Blockade blockade : worldInfo.getBlockades(guideArea.getID())) {
                if (!blockade.isApexesDefined() || !blockade.isRepairCostDefined()) continue;
                Polygon polygon = ToJts.fromRcrsBlockade(blockade);
                if (polygon.getExteriorRing().distance(myPoint) >= OptionsTool.REPAIR_DISTANCE) continue;
                double distance = polygon.getExteriorRing().distance(guidePoint);
                if (distance < minDistance) {
                    minDistance = distance;
                    nearestBlockade = blockade;
                }
            }

            logger.info("接触清理的nearestBlockade: " + nearestBlockade);
            // 清理这片障碍物
            if(nearestBlockade != null){
                timeMeClear = 0;
                ActionClear actionClear = new ActionClear(nearestBlockade);
                context.setResultAction(actionClear);
                return;
            }
        }

        double distanceToGuideCoord = guideCoord.distance(myCoord);
        // 已经足够接近引导点，开始清理
        if (distanceToGuideCoord < OptionsTool.CLOSE_ENOUGH_TO_GUIDE_POINT) {
            if (wasClearing) {
                timeMeClear += 1;
            }

            logger.info("引导点对应障碍物顶点距离我： " + myCoord.distance(blockadeVertex));

            logger.info("Close enough to guidePoint (distance=" + distanceToGuideCoord + "), start clean...");
            Action resultAction = new ActionClear(agentInfo, guideVector);
            context.setResultAction(resultAction);
            return;
        }

        // 检查是否能移动到引导点
        // 因为引导点肯定在中心线上，因此如果我和引导点在同一个 area，直接检测我和引导点的连线是否有交点
        // 否则检测我和下一条边的连线是否有交点即可
        Coordinate checkCoord;
        if (i == 0) { // 我和引导点在同一个 area
            checkCoord = guideCoord;
        } else { // 我和引导点不在同一个 area
            HFUTEdge e = edgePath.get(1);
            checkCoord = HFUTGeometryTool.getMidPointCoordinate(e);
        }
        Coordinate firstStuckCoord = areaPassableTool.getFirstStuckCoord(myCoord, checkCoord, scene.blockades());
        if (firstStuckCoord != null) { // 无法移动到 guideCoord
            logger.info("I cannot move to guideCoord");
            // 第一个卡住我的点在我的清理范围内
            double distanceToFirstStuckCoord = myCoord.distance(firstStuckCoord);
            if (distanceToFirstStuckCoord < 1.0) {
                double dx = guideCoord.x - myCoord.x;
                double dy = guideCoord.y - myCoord.y;
                Vector2D cleanVector = new Vector2D(dx, dy)
                        .normalised()
                        .scale(OptionsTool.REPAIR_DISTANCE);
                logger.info(
                        "firstStuckCoord is within my repair distance. But too close to me. Clean to guideCoord directly!");
                Action resultAction = new ActionClear(agentInfo, cleanVector);
                context.setResultAction(resultAction);
                return;
            } else if (myCoord.distance(firstStuckCoord) < OptionsTool.REPAIR_DISTANCE * 0.6) {
                double dx = firstStuckCoord.x - myCoord.x;
                double dy = firstStuckCoord.y - myCoord.y;
                Vector2D cleanVector = new Vector2D(dx, dy)
                        .normalised()
                        .scale(OptionsTool.REPAIR_DISTANCE);
                logger.info("firstStuckCoord is within my repair distance. Clean to firstStuckCoord directly!");
                Action resultAction = new ActionClear(agentInfo, cleanVector);
                context.setResultAction(resultAction);
                return;
            } else { // 否则，先尝试更接近 firstStuckCoord 一些
                logger.info("GuideCoord is out of my repair distance.");
                List<EntityID> targetPath = List.of(myPosArea.getID());
                Action resultAction = new ActionMove(targetPath, (int) firstStuckCoord.getX(),
                        (int) firstStuckCoord.getY());
                context.setResultAction(resultAction);
                context.setTargetPath(targetPath);
                return;
            }
        } else
            logger.info("I can move to guideCoord.");
        // 判断是否复用上一周期的清理动作
        Coordinate _prevGuideCoord = prevGuideCoord;
        prevGuideCoord = guideCoord;
        if (!isPrevSaveHuman && params.getBoolean("repeatCleanEnabled") && _prevGuideCoord != null) {
            Coordinate endCoord = new CoordinateXY(guideCoord.x + guideVector.getX(),
                    guideCoord.y + guideVector.getY());
            double turnAngle = angleBetween(_prevGuideCoord, guideCoord, endCoord);
            Action prevAction = agentInfo.getExecutedAction(-1);
            if (Math.abs(turnAngle - 3.14) < 0.01 &&
                    myCoord.distance(guideCoord) < OptionsTool.REPEAT_CLEAN_FACTOR * OptionsTool.REPAIR_DISTANCE &&
                    prevAction instanceof ActionClear) {
                logger.info("Repeat cleaning... ");

                timeMeClear += 1;

                context.setResultAction(prevAction);
                return;
            }
        }
//        int WhichActionToSelect = agentInfo.getTime();

        // 移动到引导点
        List<EntityID> movePath = areaIdPath.subList(0, Math.min(i + 1, areaPath.size()));
        logger.debug("prevGuideCoord=" + _prevGuideCoord + ", guideCoord=" + guideCoord + ", distanceToGuideCoord=" + distanceToGuideCoord + ", prevDistanceToGuideCoord=" + prevDistanceToGuideCoord);
        // 尝试move了4个周期发现仍然没有距离引导点更近
        /* 如果我的连续四个周期的动作都是Actionmove 同时 当前周期不是5的倍数 则执行直接清理操作*/
        if (agentInfo.getExecutedAction(-1) instanceof ActionMove &&
                agentInfo.getExecutedAction(-2) instanceof ActionMove &&
                agentInfo.getExecutedAction(-3) instanceof ActionMove &&
                agentInfo .getExecutedAction(-4) instanceof ActionMove &&
                prevDistanceToGuideCoord !=0 && _prevGuideCoord != null
            && _prevGuideCoord.distance(guideCoord) < OptionsTool.SAME_POINT_THRESHOLD
            && (prevDistanceToGuideCoord - distanceToGuideCoord < OptionsTool.DOESNT_MOVE_TO_GUIDE_COORD || distanceToGuideCoord > prevDistanceToGuideCoord)) {
            logger.info("I am not moving to guideCoord, clean directly.");
            Vector2D cleanVec = new Vector2D(guideCoord.x - myCoord.x, guideCoord.y - myCoord.y)
                    .normalised().scale(OptionsTool.REPAIR_DISTANCE);
            ActionClear resultAction1 = new ActionClear(agentInfo, cleanVec);
            context.setResultAction(resultAction1);
        } else {
            logger.info("Move to guideCoord. areaPath=" + areaPath + ", croppedPath=" + movePath);
            ActionMove resultAction = new ActionMove(movePath, (int) guideCoord.getX(), (int) guideCoord.getY());
            context.setResultAction(resultAction);
            context.setTargetPath(resultAction.getPath());
        }
        prevDistanceToGuideCoord = distanceToGuideCoord;
    }
}
