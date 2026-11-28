package hfutinvincible.tool.criterion;

import adf.core.agent.info.AgentInfo;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.human.AgentTargetPathTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import hfutinvincible.tool.path.PathUtilTool;
import hfutinvincible.tool.path.SearchPathTool;
import org.jblas.DoubleMatrix;
import rescuecore2.standard.entities.AmbulanceTeam;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Edge;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.util.List;
import java.util.Map;
import java.util.Set;

@HfutTool
@AgentType({AmbulanceTeam.class, FireBrigade.class, PoliceForce.class})
public class PathToTargetCriterion implements LifeCycle, ICriterion<Area> {
    @Autowired AgentInfo agentInfo;
    @Autowired InPartitionSearchPathTool inPartitionSearchPathTool;
    @Autowired SearchPathTool searchPathTool;
    @Autowired AreaPassableTool areaPassableTool;
    @Autowired PathUtilTool pathUtilTool;
    @Autowired AgentTargetPathTool agentTargetPathTool;
    @Autowired HumanPositionTool humanPositionTool;

    public static boolean isReachableCost(double cost) {
        return cost >= 0 && cost < Double.MAX_VALUE;
    }

    @Nonnull
    @Override
    public Map<CriterionEnum, DoubleMatrix> evaluate(@Nonnull List<Area> candidates) {
        int count = candidates.size();
        DoubleMatrix distanceSteps = DoubleMatrix.zeros(count);
        DoubleMatrix costSteps = DoubleMatrix.zeros(count);
        DoubleMatrix blockRatio = DoubleMatrix.zeros(count);
        DoubleMatrix lastVisitTime = DoubleMatrix.zeros(count);
        DoubleMatrix overlapRatio = DoubleMatrix.zeros(count);

        Area from = humanPositionTool.getMyPositionArea();
        double x = agentInfo.getX();
        double y = agentInfo.getY();
        int time = agentInfo.getTime();
        boolean police = agentInfo.me() instanceof PoliceForce;
        Set<EntityID> otherPolicePaths = agentTargetPathTool.getAreasOnOtherPfCleanPaths();

        for (int row = 0; row < count; row++) {
            Area target = candidates.get(row);
            List<HFUTEdge> path;
            double cost;
            if (police && from.equals(target)) {
                path = List.of();
                cost = 0;
            } else {
                if (!police) {
                    List<HFUTEdge> entrances = areaPassableTool.getHfutEdgesOf(target.getID());
                    if (entrances == null || entrances.isEmpty()) continue;
                }
                // Compare entrance costs from the shared graph and build only the best path.
                var cached = inPartitionSearchPathTool.getEdgePathAndCost(target);
                if (cached != null) {
                    path = cached.e0;
                    cost = cached.e1;
                } else if (!police || sharesEntrance(from, target)) {
                    // Direct moves can use a passable edge outside the graph's length cutoff.
                    var result = searchPathTool.setFromAndTo(from, target).calc();
                    path = result.getEdgePath();
                    cost = path == null ? Double.MAX_VALUE : result.getPassCost();
                } else {
                    // Police already have a graph of all routes with finite clearance costs.
                    path = null;
                    cost = Double.MAX_VALUE;
                }
            }

            if (path == null || !isReachableCost(cost)) {
                distanceSteps.put(row, Double.MAX_VALUE);
                costSteps.put(row, Double.MAX_VALUE);
                if (!police) {
                    blockRatio.put(row, Double.MAX_VALUE);
                    lastVisitTime.put(row, Double.MAX_VALUE);
                }
                continue;
            }

            double distanceInSteps = pathUtilTool.getEdgePathPassDistance(path, x, y) / OptionsTool.MOVING_DISTANCE;
            double costInSteps = cost / OptionsTool.MOVING_DISTANCE;
            if (!police) {
                distanceInSteps = (int) distanceInSteps;
                costInSteps = (int) costInSteps;
            }
            distanceSteps.put(row, distanceInSteps);
            costSteps.put(row, costInSteps);
            blockRatio.put(row, (costInSteps + 1) / (distanceInSteps + 1));

            List<Area> areas = pathUtilTool.edgePath2AreaPath(path, from, target);
            double timeSinceVisit = 0;
            int overlap = 0;
            for (Area area : areas) {
                EntityID id = area.getID();
                timeSinceVisit += time - humanPositionTool.getLastVisitTime(id);
                if (otherPolicePaths.contains(id)) overlap++;
            }
            lastVisitTime.put(row, timeSinceVisit);
            overlapRatio.put(row, areas.isEmpty() ? 0 : (double) overlap / areas.size());
        }

        return Map.of(
                CriterionEnum.stepsByPassDistanceToTarget, distanceSteps,
                CriterionEnum.stepsByPassCostToTarget, costSteps,
                CriterionEnum.blockRatio, blockRatio,
                CriterionEnum.totalLastVisitTime, lastVisitTime,
                CriterionEnum.pfCleanPathOverlapRatio, overlapRatio
        );
    }

    private static boolean sharesEntrance(Area from, Area target) {
        Edge entrance = from.getEdgeTo(target.getID());
        return entrance != null && entrance.isPassable();
    }
}
