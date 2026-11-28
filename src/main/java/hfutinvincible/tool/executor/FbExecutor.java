package hfutinvincible.tool.executor;

import adf.core.agent.action.Action;
import adf.core.agent.action.fire.ActionRescue;
import adf.core.agent.action.common.ActionMove;
import adf.core.agent.action.common.ActionRest;
import adf.core.agent.develop.DevelopData;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.module.ModuleManager;
import adf.core.agent.precompute.PrecomputeData;
import hfutinvincible.Tuple;
import hfutinvincible.Tuple2;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.debug.DebugData;
import hfutinvincible.debug.Debugger;
import hfutinvincible.debug.Painter;
import hfutinvincible.debug.paintable.Paintable;
import hfutinvincible.message.FireReinforcementMessage;
import hfutinvincible.tool.*;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.human.*;
import hfutinvincible.tool.mediator.FbMediator;
import hfutinvincible.tool.misc.HFUTGeometryTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.path.PathUtilTool;
import hfutinvincible.tool.path.SearchPathTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Candidate;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Priority;
import hfutinvincible.tool.targetprovider.FbTargetProvider;
import hfutinvincible.tool.targetprovider.FbTargetProvider.ScoredTarget;
import org.apache.log4j.Logger;
import org.locationtech.jts.geom.*;
import rescuecore2.misc.geometry.Line2D;
import rescuecore2.misc.geometry.Point2D;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.awt.*;
import java.util.*;
import java.util.List;

@HfutTool
@AgentType({FireBrigade.class})
public class FbExecutor implements LifeCycle {
    @Autowired
    Logger logger;
    @Autowired
    AgentInfo agentInfo;
    @Autowired
    WorldInfo worldInfo;
    @Autowired
    ScenarioInfo scenarioInfo;
    @Autowired
    ModuleManager moduleManager;
    @Autowired
    DevelopData developData;
    //Tools
    // 分散清理
    @Autowired
    FbTargetProvider targetProvider;

    @Autowired
    SearchPathTool searchPathTool;
    @Autowired
    AgentTargetAreaTool agentTargetAreaTool;
    @Autowired
    BuriednessTool buriednessTool;
    @Autowired
    StuckInfoTool stuckInfoTool;
    @Autowired
    TimeToDeadTool timeToDeadTool;
    @Autowired
    HumanPositionTool humanPositionTool;
    @Autowired
    MessageManageTool messageTool;
    @Autowired
    PathUtilTool pathUtilTool;
    @Autowired
    UnavailableTargetTool unavailableTargetTool;
    @Autowired
    FbMediator fbMediator;
//    @Autowired
//    FbAtStuckEscapeTool ;
    @Autowired
    AgentRestTool agentRestTool;
    @Autowired
    AreaPassableTool areaPassableTool;
    @Autowired
    FireSuppressionTool fireSuppressionTool;

    private static final GeometryFactory GF = new GeometryFactory();
    //Params
    private Params params = new Params(getClass().getSimpleName());
    private FireRoutePlanner routePlanner;

    private FireRoutePlanner routes() {
        if (routePlanner == null) {
            routePlanner = new FireRoutePlanner(agentInfo, scenarioInfo, areaPassableTool, searchPathTool, System::nanoTime);
        }
        return routePlanner;
    }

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

    @After({"AgentRestTool","FbAtStuckEscapeTool3"})
    @Override
    public void calc(CalcContext context) {
        if (agentInfo.getTime() < scenarioInfo.getKernelAgentsIgnoreuntil()) {
            return;
        }
        final Area mePosArea = humanPositionTool.getMyPositionArea();
        final Set<EntityID> changedEntities = worldInfo.getChanged().getChangedEntities();

        var rescueDecision = fbMediator.rescueDecision();
        rescueDecision.receiveReinforcements(messageTool.getReceivedMessages(FireReinforcementMessage.class));
        List<Human> knownBuried = rescueDecision.knownBuried(mePosArea);
        // Only dig a person whose presence was confirmed by this turn's observation.
        List<Human> observedBuried = knownBuried.stream()
                .filter(human -> changedEntities.contains(human.getID())).toList();
        var request = rescueDecision.helpRequest(mePosArea);
        if (request != null && respondToReinforcement(request, mePosArea, observedBuried, changedEntities, context)) return;
        List<Candidate> onsite = rescueDecision.rank(mePosArea, 0, observedBuried);
        if (rescueHere(mePosArea, onsite, Priority.FEASIBLE, context)) return;
        if (mePosArea instanceof Building && knownBuried.isEmpty()) {
            unavailableTargetTool.setUnavailableAndWait(mePosArea.getID(), UnavailableType.noBuried,
                    Math.max(1, params.getInt("waitForNoBuried", 10)), true);
        }
        Debugger.withDebugData(agentInfo,debugData -> {
            debugData.calcTargetOrNot = false;
        });


        List<ScoredTarget> targets = targetProvider.getSortedTargets();
        Debugger.withDebugData(agentInfo, debugData -> {
            debugData.sortedTargetsAndScores = targets.stream().map(ScoredTarget::displayScore).toList();
            debugData.calcTargetOrNot = true;
        });
        if (moveToRescue(mePosArea, targets, Priority.FEASIBLE, changedEntities, context)
                || rescueHere(mePosArea, onsite, Priority.UNCONFIRMED, context)
                || moveToRescue(mePosArea, targets, Priority.UNCONFIRMED, changedEntities, context)) return;
        if (fireSuppressionTool.trySuppress(mePosArea, changedEntities, context,
                road -> getAction(mePosArea, road, context, changedEntities))) return;
        if (rescueHere(mePosArea, onsite, Priority.LATE, context)
                || moveToRescue(mePosArea, targets, Priority.LATE, changedEntities, context)) return;
        for (ScoredTarget target : targets) {
            if (!target.victims().isEmpty() || !fbMediator.mayExplore(target.building(), target.arrival())) continue;
            if (moveToTarget(mePosArea, target, changedEntities, context)) return;
        }
        context.clear();
        // TODO 连续三个周期都在原地休息则尝试寻找一个其他的目标
        EntityID myPosAreaId = humanPositionTool.getMyPositionAreaId();
        Area myPosArea = (Area) worldInfo.getEntity(myPosAreaId);
        if(agentInfo.getExecutedAction(-1)  instanceof ActionRest &&agentInfo.getExecutedAction(-2) instanceof ActionRest
                && agentInfo.getExecutedAction(-3) instanceof ActionRest){
            logger.info("I have been rest for 3 times,try to find another target ");
            Point2D myPos = new Point2D(agentInfo.getX(), agentInfo.getY());
            if(myPosArea != null){
                // 向周围没有障碍物的area移动
                List<EntityID> neighbours = myPosArea.getNeighbours();
                logger.info("try to move to the neighbor area to get rid");
                for(EntityID areaId : neighbours){
                    Collection<Blockade> blockades = worldInfo.getBlockades(areaId);
                    Area area = (Area) worldInfo.getEntity(areaId);
                    if(blockades.isEmpty()){
                        ArrayList<EntityID> path = new ArrayList<>();
                        path.add(myPosAreaId);
                        path.add(areaId);
                        context.setResultAction(new ActionMove(path, area.getX(), area.getY()));
                        context.setResultTarget(area);
                        logger.info("Area：" + areaId + "：blockades is empty：" + blockades);
                        return ;
                    }
                }

                ///////////////////////
                logger.info("try to move to the neighbor area central");
                for (EntityID neighborId : neighbours) {
                    Area neighbor = (Area) worldInfo.getEntity(neighborId);
                    // 条件,选取一个合适的area前往
                    int[] apexes = neighbor.getApexList();
                    // 获取当前Area距离我最近的一条边
                    Line2D closestEdgeOfAreaToMe = HFUTGeometryTool.getClosetLineOnPolygon(myPos, apexes);
                    Point2D midPoint = HFUTGeometryTool.getMidPoint(closestEdgeOfAreaToMe);

                    // 检查中心线的通行情况
                    LineString centerLs = GF.createLineString(new Coordinate[]{
                            new CoordinateXY(agentInfo.getX(), agentInfo.getY()),
                            HFUTGeometryTool.getMidPointCoordinate(closestEdgeOfAreaToMe)
                    });
                    List<EntityID> areas = new ArrayList<>();
                    areas.add(myPosAreaId);
                    areas.add(neighborId);
                    Geometry[] blockades = areas.stream()
                            .map(areaPassableTool::getBlockadePolygonOf)
                            .filter(Objects::nonNull)
                            .toArray(Geometry[]::new);

                    GeometryCollection gc = GF.createGeometryCollection(blockades);
                    Geometry joinedBlockades = gc.union();

                    // 不能到相邻area
                    if(joinedBlockades.intersects(centerLs)){
                        centerLs = GF.createLineString(new Coordinate[]{
                                new CoordinateXY(agentInfo.getX(), agentInfo.getY()),
                                new CoordinateXY(myPosArea.getX(), myPosArea.getY())
                        });
                        if(joinedBlockades.intersects(centerLs)){
                            continue;
                        }
                        // 能到当前area中心
                        context.setResultAction(new ActionMove(List.of(myPosAreaId), myPosArea.getX(), myPosArea.getY()));
                        context.setResultTarget(myPosArea);
                        logger.info("As an alternative, move to myPosArea： " + myPosArea);
                        return ;
                    }

                    ArrayList<EntityID> path = new ArrayList<>();
                    path.add(myPosAreaId);
                    path.add(neighborId);
                    context.setResultAction(new ActionMove(path, (int) midPoint.getX(), (int) midPoint.getY()));
                    context.setResultTarget(neighbor);
                    logger.info("move to the neighbor Area： " + neighbor);
                    return ;
                }
            }
        }
    }

    private boolean rescueHere(Area site, List<Candidate> onsite, Priority priority, CalcContext context) {
        for (Candidate victim : onsite) {
            if (victim.priority() != priority || !fbMediator.isAllowed(site, victim)) continue;
            context.setResultTarget(site);
            context.setResultAction(new ActionRescue(victim.id()));
            var reinforcement = fbMediator.rescueDecision().requestReinforcement(site, victim);
            if (reinforcement != null) messageTool.addMessage(reinforcement);
            logger.info("Rescuing " + victim.id() + ", buriedness=" + victim.buriedness());
            return true;
        }
        return false;
    }

    private boolean moveToRescue(Area here, List<ScoredTarget> targets, Priority priority,
                                 Set<EntityID> changedEntities, CalcContext context) {
        for (ScoredTarget target : targets) {
            if (target.victims().isEmpty() || target.victims().get(0).priority() != priority) continue;
            if (moveToTarget(here, target, changedEntities, context)) return true;
        }
        return false;
    }

    private boolean moveToTarget(Area here, ScoredTarget target, Set<EntityID> changedEntities, CalcContext context) {
        if (!routes().canTry(here, target.building())) return false;
        getAction(here, target.building(), context, changedEntities);
        if (context.getResultAction() == null) return false;
        context.setResultTarget(target.building());
        context.setResultScore(target.score());
        return true;
    }

    private boolean respondToReinforcement(FireReinforcementMessage request, Area here,
                                           List<Human> observedBuried, Set<EntityID> changedEntities,
                                           CalcContext context) {
        Area site = (Area) worldInfo.getEntity(request.area());
        if (here.equals(site)) {
            if (observedBuried.stream().noneMatch(human -> human.getID().equals(request.victim()))) return false;
            context.setResultAction(new ActionRescue(request.victim()));
        } else {
            if (unavailableTargetTool.isUnavailable(site.getID(), UnavailableType.block)
                    || !routes().canTry(here, site)) return false;
            getAction(here, site, context, changedEntities);
            if (context.getResultAction() == null) return false;
        }
        context.setResultTarget(site);
        messageTool.addMessage(request.accept());
        return true;
    }

    @Override
    public void afterCalc(CalcContext context) {
        if (routePlanner != null) routePlanner.keepOnlySelectedPath(context.getTargetPath());
        if (!scenarioInfo.isDebugMode()) return;
        drawTargetPath(context, Debugger.getPainterOfAgent(agentInfo));
    }

    void drawTargetPath(CalcContext context, Painter<?> painter) {
        List<EntityID> targetPath = context.getTargetPath();
        if (painter == null || painter == Painter.EMPTY || targetPath == null) return;
        for (EntityID areaId : targetPath) {
            if (worldInfo.getEntity(areaId) instanceof Area area) {
                painter.addPaintables("FbSearchPathDebug", false,
                        Paintable.shape(area.getShape(), Paintable.addAlpha(Color.ORANGE, 40), true));
            }
        }
    }
    void getAction(
            @Nonnull Area mePosArea,
            @Nonnull Area target,
            @Nonnull CalcContext context,
            @Nonnull Set<EntityID> changedEntities
    ) {
        // 已经到了 targetArea
        if (mePosArea.equals(target)) {
            logger.info("Already reach " + target + ", and no rescue action is extracted. change another target!");
            return;
        }
        // 否则向 targetArea 移动
        FireRoutePlanner.Route route = routes().plan(mePosArea, target);
        if (route.status() == FireRoutePlanner.Status.DEFERRED) return;
        if (route.status() == FireRoutePlanner.Status.UNREACHABLE) {
            logger.info("Cannot find a path to " + target + ", change another target!!");
            if (target instanceof Building)
                unavailableTargetTool.waitForFireTargetAccess(target.getID(), null,
                        Math.max(1, params.getInt("waitForBlock", 10)));
            return;
        }
        List<EntityID> resultIdPath = route.path();

        // 通行性检测：找到路径上第一个堵住的 area，如果在我的视野内，说明肯定走不过去
        // 此时更新 blockedTargets 以通知 pf 来救，并返回 null 要求换一个目标
        EntityID firstImpassableAreaId = pathUtilTool.getFirstImpassableAreaIdOfAreaIdPath(
                (int) agentInfo.getX(), (int) agentInfo.getY(), resultIdPath);
        if (firstImpassableAreaId != null && changedEntities.contains(firstImpassableAreaId)) {
            unavailableTargetTool.waitForFireTargetAccess(target.getID(), firstImpassableAreaId,
                    Math.max(1, params.getInt("waitForBlock", 10)));
            logger.info("Cannot move to " + target + ", change another target!!");
            return;
        }
        logger.info("I can move to " + target);
        context.setResultAction(new ActionMove(resultIdPath));
        context.setTargetPath(resultIdPath);
        routes().retain(route);
    }

}
