package hfutinvincible.tool.path;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import java.util.*;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class InPartitionSearchPathToolTest {
    private static HFUTEdge edge(int x) { return new HFUTEdge(new Edge(x, 0, x, 4000)); }

    private static final class Scene {
        final Road from = new Road(new EntityID(1));
        final Road alternate = new Road(new EntityID(2));
        final Building destination = new Building(new EntityID(3));
        final FireBrigade firefighter = new FireBrigade(new EntityID(10));
        final HFUTEdge start = edge(0), shortcut = edge(10_000), end = edge(20_000);
        final InPartitionSearchPathTool tool = new InPartitionSearchPathTool();
        Area origin = from;
        double x, y;
        double seed = 10;
        double shortcutCost = 20;
        long revision;
        int traversals;

        Scene() {
            tool.logger = Logger.getLogger("global-path-cost-test");
            tool.agentInfo = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null),
                    new StandardWorldModel()) {
                @Override public Area getPositionArea() { return origin; }
                @Override public double getX() { return x; }
                @Override public double getY() { return y; }
                @Override public StandardEntity me() { return firefighter; }
            };
            tool.areaPassableTool = new AreaPassableTool() {
                @Override public List<HFUTEdge> getHfutEdgesOf(EntityID id) {
                    return id.equals(destination.getID()) ? List.of(end) : List.of(start);
                }
                @Override public Set<HFUTEdge> getAdjacentEdges(HFUTEdge edge) {
                    traversals++;
                    if (edge.equals(start)) return Set.of(shortcut, end);
                    return edge.equals(shortcut) ? Set.of(end) : Set.of();
                }
                @Override public double getPoint2EdgePassCostByAgentType(Coordinate point, Area area,
                        HFUTEdge edge, Class<? extends StandardEntity> type) { return seed; }
                @Override public BiFunction<HFUTEdge, HFUTEdge, Double> getEdgePairPassCostEvaluatorByType(
                        Class<? extends StandardEntity> type) {
                    return (a, b) -> a.equals(start) && b.equals(end) ? 100.0 : shortcutCost;
                }
                @Override public long getCostRevision() { return revision; }
            };
        }

        void nextCycle() {
            tool.agentInfo.setTime(tool.agentInfo.getTime() + 1);
            tool.updateInfo(null);
        }
    }

    @Test void reusesDistancesOnlyAtTheExactPositionAndSameCosts() {
        Scene s = new Scene();
        s.nextCycle();
        int first = s.traversals;
        assertEquals(50.0, s.tool.getCostOrDefault(s.destination));
        s.nextCycle();
        assertEquals(first, s.traversals);

        s.x += 1;
        s.nextCycle();
        assertEquals(first * 2, s.traversals);
        s.y += 1;
        s.nextCycle();
        assertEquals(first * 3, s.traversals);
        s.origin = s.alternate;
        s.nextCycle();
        assertEquals(first * 4, s.traversals);

        s.seed = 11;
        s.nextCycle();
        assertEquals(first * 5, s.traversals);
        assertEquals(51.0, s.tool.getCostOrDefault(s.destination));

        s.shortcutCost = 25;
        s.revision++;
        s.nextCycle();
        assertEquals(first * 6, s.traversals);
        assertEquals(61.0, s.tool.getCostOrDefault(s.destination));
    }

    @Test void replacesAnInitiallyExpensiveRouteWithoutExpandingAStaleQueueEntry() {
        Scene s = new Scene();
        s.nextCycle();
        var result = s.tool.getEdgePathAndCost(s.end);
        assertNotNull(result);
        assertEquals(List.of(s.start, s.shortcut, s.end), result.e0);
        assertEquals(50.0, result.e1);
        assertEquals(3, s.traversals);
    }
}
