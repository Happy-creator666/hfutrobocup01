package hfutinvincible.tool.targetprovider;

import adf.core.agent.info.WorldInfo;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.criterion.ColumnIndexedDoubleMatrix;
import hfutinvincible.tool.criterion.CriterionEnum;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.StuckInfoTool;
import hfutinvincible.tool.human.TargetBlockTool;
import hfutinvincible.tool.partition.Partition;
import hfutinvincible.tool.partition.SinglePartition;
import hfutinvincible.tool.partition.StaticPartitionTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import org.apache.log4j.Logger;
import org.jblas.DoubleMatrix;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Edge;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardEntity;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static hfutinvincible.tool.criterion.CriterionEnum.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PfTargetProviderTest {

    @Test
    void includesReportedRoadsOutsidePartitionAndChecksEachStuckNeighbourOnce() {
        StandardWorldModel model = new StandardWorldModel();
        Road here = road(50);
        Road reported = road(10);
        Road stuck = road(30);
        Road neighbour = road(20);
        Road waiting = road(40);
        stuck.setEdges(List.of(new Edge(0, 0, 1000, 0, neighbour.getID()),
                new Edge(1000, 0, 1000, 1000, waiting.getID())));
        for (Road road : List.of(here, reported, stuck, neighbour, waiting)) model.addEntity(road);

        PfTargetProvider provider = new PfTargetProvider();
        provider.logger = Logger.getLogger("pf-candidate-test");
        provider.worldInfo = new WorldInfo(model);
        provider.staticPartitionTool = new StaticPartitionTool() {
            @Override public Partition<EntityID> getWorkingPartition() {
                return new SinglePartition<>(1, Set.of(here.getID(), waiting.getID()), here.getID());
            }
        };
        provider.targetBlockTool = new TargetBlockTool() {
            @Override public Set<EntityID> getBlockedAreaIds() { return Set.of(reported.getID()); }
        };
        provider.stuckInfoTool = new StuckInfoTool() {
            @Override public Stream<EntityID> getStuckHumanIds(int ttl) {
                return Stream.of(new EntityID(101), new EntityID(102));
            }
        };
        provider.humanPositionTool = new HumanPositionTool() {
            @Override public Area getMyPositionArea() { return here; }
            @Override public EntityID getPositionAreaId(EntityID id) { return stuck.getID(); }
        };
        provider.unavailableTargetTool = new UnavailableTargetTool() {
            @Override public boolean isUnavailable(EntityID id, UnavailableType... types) {
                return id.equals(waiting.getID());
            }
        };
        Map<EntityID, Integer> costRequests = new HashMap<>();
        provider.inPartitionSearchPathTool = new InPartitionSearchPathTool() {
            @Override public double getCostOrDefault(StandardEntity area) {
                costRequests.merge(area.getID(), 1, Integer::sum);
                return 1000;
            }
        };

        assertEquals(List.of(reported, neighbour, stuck, here), provider.generateCandidates());
        assertEquals(Map.of(stuck.getID(), 1, neighbour.getID(), 1), costRequests);
    }

    @Test
    void appliesWeightsIndependentlyAndProtectsPriorityTiersFromPreviousTargetBonus() {
        ColumnIndexedDoubleMatrix matrix = new ColumnIndexedDoubleMatrix(6);
        columns(matrix, stepsByPassCostToTarget, 2, 2, 8, 6, 7, Double.MAX_VALUE);
        columns(matrix, priorityOfStuckHuman, 0, 1, 0, 0, 0, 100);
        columns(matrix, isRefugeEntrance, 1, 0, 0, 0, 0, 1);
        columns(matrix, impassableRatio, 1, 1, 1, 1, 0, 1);
        columns(matrix, atTargetPathPriority, 0, 0, 0, 0, 0, 0);
        columns(matrix, fbTargetPathPriority, 0, 0, 0, 0, 0, 0);
        columns(matrix, buildingEntranceProximity, 1, 1, 1, 1, 0, 1);
        columns(matrix, blockTargetPriority, 0, 0, 1, 0, 0, 100);
        columns(matrix, isInMyAssignedPartition, 1, 1, 1, 1, 1, 1);
        columns(matrix, prevScore, 0, 0, 0, 0, 0.9, 0);
        columns(matrix, pfCleanPathOverlapRatio, 0, 0, 0, 0, 0, 0);
        columns(matrix, blockRatio, 1, 1, 1.5, 1, 1, 0);
        columns(matrix, helpOuchCount, 0, 0, 0, 0, 1, 0);
        columns(matrix, totalLastVisitTime, 0, 0, 0, 0, 1, 0);
        columns(matrix, refugeEntranceProximity, 0, 0, 0, 0, 1, 0);

        DoubleMatrix scores = new PfTargetProvider().evaluate(matrix);

        assertEquals(5 + 0.8 * (0.25 + 0.4) / 1.2, scores.get(0), 1e-9);
        assertEquals(5 + 0.8 * (0.25 + 0.35) / 1.2, scores.get(1), 1e-9);
        assertEquals(3 + 0.8 * (0.35 + 0.4) / 1.05, scores.get(2), 1e-9);
        assertTrue(scores.get(1) > scores.get(2));
        assertTrue(scores.get(2) > scores.get(3));
        assertTrue(scores.get(3) > scores.get(4));
        assertEquals(-1, scores.get(5));
        assertEquals(1, matrix.get(2, "isSecondLevel"));
        assertEquals(0, matrix.get(5, "isFirstLevel"));
    }

    private static void columns(ColumnIndexedDoubleMatrix matrix, CriterionEnum name, double... values) {
        matrix.addColumn(name, new DoubleMatrix(values));
    }

    private static Road road(int id) {
        Road road = new Road(new EntityID(id));
        road.setEdges(List.of());
        return road;
    }
}
