package hfutinvincible.tool.path;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import hfutinvincible.Tuple2;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.misc.HFUTGeometryTool;
import hfutinvincible.tool.misc.OptionsTool;
import org.apache.log4j.Logger;
import org.locationtech.jts.geom.CoordinateXY;
import rescuecore2.standard.entities.AmbulanceTeam;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.standard.entities.StandardEntity;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.*;
import java.util.function.BiFunction;

@HfutTool
@AgentType({AmbulanceTeam.class, FireBrigade.class, PoliceForce.class})
public class InPartitionSearchPathTool implements LifeCycle {
    @Autowired Logger logger;
    @Autowired AgentInfo agentInfo;
    @Autowired AreaPassableTool areaPassableTool;

    private record QueueEntry(HFUTEdge edge, double cost) {}
    private record SearchInputs(EntityID area, double x, double y, long costRevision, List<QueueEntry> exits) {}

    private final Map<HFUTEdge, HFUTEdge> predecessorMap = new HashMap<>();
    private final Map<HFUTEdge, Double> passCostMap = new HashMap<>();
    private final PriorityQueue<QueueEntry> frontier = new PriorityQueue<>(Comparator.comparingDouble(QueueEntry::cost));
    private SearchInputs previousInputs;

    @Override
    @After({"AreaPassableTool"})
    public void updateInfo(MessageManager messageManager) {
        long startedAt = System.nanoTime();
        Area from = agentInfo.getPositionArea();
        CoordinateXY position = new CoordinateXY(agentInfo.getX(), agentInfo.getY());
        Class<? extends StandardEntity> agentType = agentInfo.me().getClass();
        List<HFUTEdge> exits = areaPassableTool.getHfutEdgesOf(from.getID());
        List<QueueEntry> seeds = new ArrayList<>();
        if (exits != null) {
            for (HFUTEdge edge : exits) {
                double cost = areaPassableTool.getPoint2EdgePassCostByAgentType(position, from, edge, agentType);
                if (Double.isFinite(cost)) seeds.add(new QueueEntry(edge, cost));
            }
        }

        // The local free-space polygon can change a start cost without changing any edge pair.
        SearchInputs inputs = new SearchInputs(from.getID(), position.x, position.y,
                areaPassableTool.getCostRevision(), List.copyOf(seeds));
        boolean reuse = inputs.equals(previousInputs);
        if (!reuse) {
            previousInputs = null;
            try {
                dijkstra(seeds, areaPassableTool.getEdgePairPassCostEvaluatorByType(agentType));
                previousInputs = inputs;
            } catch (RuntimeException failure) {
                frontier.clear();
                passCostMap.clear();
                predecessorMap.clear();
                throw failure;
            }
        }
        if (logger.isInfoEnabled()) {
            logger.info("Global path costs: cycle=" + agentInfo.getTime() + ", reused=" + reuse
                    + ", reachableEdges=" + passCostMap.size() + ", elapsedUs=" + (System.nanoTime() - startedAt) / 1_000);
        }
    }

    @Nullable
    public Tuple2<LinkedList<HFUTEdge>, Double> getEdgePathAndCost(@Nonnull HFUTEdge toEdge) {
        Double cost = passCostMap.get(toEdge);
        if (cost == null) return null;
        LinkedList<HFUTEdge> path = new LinkedList<>();
        for (HFUTEdge edge = toEdge; edge != null; edge = predecessorMap.get(edge)) {
            path.addFirst(edge);
        }
        return Tuple2.of(path, cost);
    }

    @Nullable
    public Tuple2<LinkedList<HFUTEdge>, Double> getEdgePathAndCost(@Nonnull StandardEntity toArea) {
        HFUTEdge best = bestEntrance(toArea);
        return best == null ? null : getEdgePathAndCost(best);
    }

    @Nullable
    public Double getCost(@Nonnull HFUTEdge toEdge) {
        return passCostMap.get(toEdge);
    }

    public double getCostOrDefault(@Nonnull HFUTEdge toEdge) {
        return passCostMap.getOrDefault(toEdge, Double.MAX_VALUE);
    }

    public double getCostOrDefault(@Nonnull StandardEntity toArea) {
        HFUTEdge best = bestEntrance(toArea);
        return best == null ? Double.MAX_VALUE : passCostMap.get(best);
    }

    @Nullable
    private HFUTEdge bestEntrance(StandardEntity toArea) {
        List<HFUTEdge> edges = areaPassableTool.getHfutEdgesOf(toArea.getID());
        if (edges == null) return null;
        HFUTEdge best = null;
        double bestCost = Double.MAX_VALUE;
        for (HFUTEdge edge : edges) {
            double cost = getCostOrDefault(edge);
            if (cost < bestCost) {
                best = edge;
                bestCost = cost;
            }
        }
        return best;
    }

    private void dijkstra(List<QueueEntry> seeds, BiFunction<HFUTEdge, HFUTEdge, Double> edgeCost) {
        predecessorMap.clear();
        passCostMap.clear();
        for (QueueEntry seed : seeds) {
            if (seed.cost() < getCostOrDefault(seed.edge())) {
                passCostMap.put(seed.edge(), seed.cost());
                frontier.add(seed);
            }
        }

        // The existing per-agent adjacency graph already contains all map edges.
        while (!frontier.isEmpty()) {
            QueueEntry current = frontier.remove();
            if (current.cost() != getCostOrDefault(current.edge())) continue;
            for (HFUTEdge neighbour : areaPassableTool.getAdjacentEdges(current.edge())) {
                if (HFUTGeometryTool.getLength(neighbour.getEdge()) < OptionsTool.EDGE_PASSABLE_MIN_LENGTH) continue;
                double cost = current.cost() + edgeCost.apply(current.edge(), neighbour);
                if (cost < getCostOrDefault(neighbour)) {
                    passCostMap.put(neighbour, cost);
                    predecessorMap.put(neighbour, current.edge());
                    frontier.add(new QueueEntry(neighbour, cost));
                }
            }
        }
    }
}
