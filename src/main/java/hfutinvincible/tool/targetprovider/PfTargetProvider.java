package hfutinvincible.tool.targetprovider;

import adf.core.agent.info.WorldInfo;
import adf.core.agent.precompute.PrecomputeData;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.criterion.*;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.StuckInfoTool;
import hfutinvincible.tool.human.TargetBlockTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.partition.StaticPartitionTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import org.jblas.DoubleMatrix;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.standard.entities.Road;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@HfutTool
@AgentType({PoliceForce.class})
public class PfTargetProvider extends CriteriaBasedTargetProvider<Area> implements LifeCycle {
    private static final double MAX_STUCK_TRAVEL_STEPS = 5;
    private static final double QUALITY_WEIGHT = 0.8;
    private static final double CONTINUE_BONUS = 0.15;

    @Autowired WorldInfo worldInfo;
    @Autowired StaticPartitionTool staticPartitionTool;
    @Autowired UnavailableTargetTool unavailableTargetTool;
    @Autowired StuckInfoTool stuckInfoTool;
    @Autowired HumanPositionTool humanPositionTool;
    @Autowired InPartitionSearchPathTool inPartitionSearchPathTool;
    @Autowired TargetBlockTool targetBlockTool;

    @Autowired AreaEdgePairPassableCriterion areaEdgePairPassableCriterion;
    @Autowired BuildingEntranceProximityCriterion buildingEntranceProximityCriterion;
    @Autowired PathToTargetCriterion pathToTargetCriterion;
    @Autowired RefugeEntranceProximityCriterion refugeEntranceProximityCriterion;
    @Autowired StuckHumanConditionCriterion stuckHumanConditionCriterion;
    @Autowired UnavailableCriterion unavailableCriterion;
    @Autowired FbAndAtsTargetPathCriteria fbAndAtsTargetPathCriteria;
    @Autowired PartitionCriterion partitionCriterion;
    @Autowired TargetBlockCriterion targetBlockCriterion;
    @Autowired PrevScoreCriterion prevScoreCriterion;
    @Autowired HelpOuchCriterion helpOuchCriterion;

    private final Params params = new Params("PfTargetProvider");
    private Area prevTarget;

    @Override
    public void resume(PrecomputeData precomputeData) {
        preparate();
    }

    @Override
    public void preparate() {
        setCriteria(
                areaEdgePairPassableCriterion,
                buildingEntranceProximityCriterion,
                pathToTargetCriterion,
                refugeEntranceProximityCriterion,
                stuckHumanConditionCriterion,
                unavailableCriterion,
                fbAndAtsTargetPathCriteria,
                partitionCriterion,
                targetBlockCriterion,
                prevScoreCriterion,
                helpOuchCriterion
        );
    }

    @Override
    public void afterCalc(CalcContext context) {
        prevTarget = context.getResultAction() == null ? null : context.getTarget();
    }

    @Nonnull
    @Override
    protected List<Area> generateCandidates() {
        Set<Area> candidates = new HashSet<>();
        staticPartitionTool.getWorkingPartition().getElements()
                .forEach(id -> addRoadCandidate(candidates, id));
        for (EntityID id : targetBlockTool.getBlockedAreaIds()) {
            addRoadCandidate(candidates, id);
        }

        Set<EntityID> stuckPlaces = new HashSet<>();
        stuckInfoTool.getStuckHumanIds(OptionsTool.IGNORE_STUCK_HUMAN_AFTER)
                .map(humanPositionTool::getPositionAreaId)
                .filter(Objects::nonNull)
                .distinct()
                .forEach(id -> {
                    if (worldInfo.getEntity(id) instanceof Area area) {
                        stuckPlaces.add(id);
                        stuckPlaces.addAll(area.getNeighbours());
                    }
                });
        Area here = humanPositionTool.getMyPositionArea();
        for (EntityID id : stuckPlaces) {
            if (!(worldInfo.getEntity(id) instanceof Area area) || candidates.contains(area)) continue;
            if (here.equals(area) || inPartitionSearchPathTool.getCostOrDefault(area)
                    < MAX_STUCK_TRAVEL_STEPS * OptionsTool.MOVING_DISTANCE) {
                candidates.add(area);
            }
        }

        if (prevTarget != null) candidates.add(prevTarget);
        // The ranking sort is stable. Starting with ascending IDs makes equal scores deterministic.
        List<Area> result = candidates.stream()
                .filter(area -> !unavailableTargetTool.isUnavailable(area.getID(), UnavailableType.pfNoAction))
                .sorted(Comparator.comparingInt(area -> area.getID().getValue()))
                .toList();
        if (logger.isDebugEnabled()) logger.debug("Police candidates: " + result.size());
        return result;
    }

    private void addRoadCandidate(Set<Area> candidates, EntityID id) {
        if (worldInfo.getEntity(id) instanceof Road road) candidates.add(road);
    }

    @Nonnull
    @Override
    protected DoubleMatrix evaluate(@Nonnull ColumnIndexedDoubleMatrix matrix) {
        int rows = matrix.getRowNum();
        DoubleMatrix firstLevel = DoubleMatrix.zeros(rows);
        DoubleMatrix secondLevel = DoubleMatrix.zeros(rows);
        DoubleMatrix thirdLevel = DoubleMatrix.zeros(rows);
        DoubleMatrix firstLevelScore = DoubleMatrix.zeros(rows);
        DoubleMatrix secondLevelScore = DoubleMatrix.zeros(rows);
        DoubleMatrix thirdLevelScore = DoubleMatrix.zeros(rows);
        DoubleMatrix othersScore = DoubleMatrix.zeros(rows);
        DoubleMatrix finalScore = DoubleMatrix.zeros(rows);

        int travel = matrix.getColumnIndex(CriterionEnum.stepsByPassCostToTarget.toString());
        int stuck = matrix.getColumnIndex(CriterionEnum.priorityOfStuckHuman.toString());
        int refuge = matrix.getColumnIndex(CriterionEnum.isRefugeEntrance.toString());
        int impassable = matrix.getColumnIndex(CriterionEnum.impassableRatio.toString());
        int ambulancePath = matrix.getColumnIndex(CriterionEnum.atTargetPathPriority.toString());
        int firePath = matrix.getColumnIndex(CriterionEnum.fbTargetPathPriority.toString());
        int entrance = matrix.getColumnIndex(CriterionEnum.buildingEntranceProximity.toString());
        int reported = matrix.getColumnIndex(CriterionEnum.blockTargetPriority.toString());
        int assigned = matrix.getColumnIndex(CriterionEnum.isInMyAssignedPartition.toString());
        int previous = matrix.getColumnIndex(CriterionEnum.prevScore.toString());

        Range travelRange = new Range(matrix, CriterionEnum.stepsByPassCostToTarget, travel);
        Range stuckRange = new Range(matrix, CriterionEnum.priorityOfStuckHuman, travel);
        Range refugeRange = new Range(matrix, CriterionEnum.isRefugeEntrance, travel);
        Range overlapRange = new Range(matrix, CriterionEnum.pfCleanPathOverlapRatio, travel);
        Range reportRange = new Range(matrix, CriterionEnum.blockTargetPriority, travel);
        Range blockageRange = new Range(matrix, CriterionEnum.blockRatio, travel);
        Range helpRange = new Range(matrix, CriterionEnum.helpOuchCount, travel);
        Range visitRange = new Range(matrix, CriterionEnum.totalLastVisitTime, travel);
        Range refugeProximityRange = new Range(matrix, CriterionEnum.refugeEntranceProximity, travel);

        // Each weight applies to its own factor, and the weighted average fits within its priority band.
        Level first = new Level(5, List.of(
                feature(travelRange, true, "1stw-stepsByPassCostToTarget"),
                feature(stuckRange, false, "1stw-priorityOfStuckHuman"),
                feature(refugeRange, false, "1stw-RefugeEntrance"),
                feature(overlapRange, true, "1stw-pfCleanPathOverlapRatio")));
        Level second = new Level(3, List.of(
                feature(travelRange, true, "2stw-stepsByPassCostToTarget"),
                feature(reportRange, false, "2stw-blockTargetPriority"),
                feature(blockageRange, false, "2stw-blockRatio")));
        Level third = new Level(1, List.of(
                feature(travelRange, true, "3stw-stepsByPassCostToTarget"),
                feature(helpRange, false, "3stw-helpOuchCount")));
        Level others = new Level(0, List.of(
                feature(refugeProximityRange, false, "4stw-refugeEntranceProximity"),
                feature(visitRange, false, "4stw-totalVisitCount"),
                feature(blockageRange, false, "4stw-blockRatio"),
                feature(helpRange, false, "4stw-helpOuchCount")));

        for (int row = 0; row < rows; row++) {
            if (!PathToTargetCriterion.isReachableCost(matrix.get(row, travel))) {
                finalScore.put(row, -1);
                continue;
            }
            double previousScore = matrix.get(row, previous);
            boolean blocked = matrix.get(row, impassable) > 0;
            double score;
            if (matrix.get(row, stuck) > 0 || blocked && (matrix.get(row, refuge) > 0
                    || matrix.get(row, ambulancePath) > 0 || matrix.get(row, firePath) > 0)) {
                score = first.score(matrix, row, previousScore, 1);
                firstLevel.put(row, 1);
                firstLevelScore.put(row, score);
            } else if (blocked && matrix.get(row, reported) > 0) {
                score = second.score(matrix, row, previousScore, 1);
                secondLevel.put(row, 1);
                secondLevelScore.put(row, score);
            } else if (blocked && matrix.get(row, entrance) >= 0.5) {
                score = third.score(matrix, row, previousScore, 1);
                thirdLevel.put(row, 1);
                thirdLevelScore.put(row, score);
            } else {
                double sectorPreference = matrix.get(row, assigned) > 0 ? 1 : 0.1;
                score = others.score(matrix, row, previousScore, sectorPreference);
                othersScore.put(row, score);
            }
            finalScore.put(row, score);
        }

        matrix.addColumn("isFirstLevel", firstLevel);
        matrix.addColumn("isSecondLevel", secondLevel);
        matrix.addColumn("isThirdLevel", thirdLevel);
        matrix.addColumn("firstLevelScore", firstLevelScore);
        matrix.addColumn("secondLevelScore", secondLevelScore);
        matrix.addColumn("thirdLevelScore", thirdLevelScore);
        matrix.addColumn("othersScore", othersScore);
        matrix.addColumn("finalScore", finalScore);
        return finalScore;
    }

    private Feature feature(Range range, boolean preferSmaller, String weightKey) {
        return new Feature(range, preferSmaller, params.getDouble(weightKey));
    }

    private static final class Range {
        private final int column;
        private final double min;
        private final double max;

        Range(ColumnIndexedDoubleMatrix matrix, CriterionEnum criterion, int travelColumn) {
            column = matrix.getColumnIndex(criterion.toString());
            double lowest = Double.POSITIVE_INFINITY;
            double highest = Double.NEGATIVE_INFINITY;
            for (int row = 0; row < matrix.getRowNum(); row++) {
                if (!PathToTargetCriterion.isReachableCost(matrix.get(row, travelColumn))) continue;
                double value = matrix.get(row, column);
                lowest = Math.min(lowest, value);
                highest = Math.max(highest, value);
            }
            min = lowest;
            max = highest;
        }

        double normalized(ColumnIndexedDoubleMatrix matrix, int row, boolean preferSmaller) {
            if (min >= max) return 0;
            double value = matrix.get(row, column);
            return preferSmaller ? (max - value) / (max - min) : (value - min) / (max - min);
        }
    }

    private record Feature(Range range, boolean preferSmaller, double weight) {
        double weightedValue(ColumnIndexedDoubleMatrix matrix, int row) {
            return range.normalized(matrix, row, preferSmaller) * weight;
        }
    }

    private record Level(double base, List<Feature> features, double totalWeight) {
        Level(double base, List<Feature> features) {
            this(base, features, features.stream().mapToDouble(Feature::weight).sum());
        }

        double score(ColumnIndexedDoubleMatrix matrix, int row, double previousScore, double sectorPreference) {
            double total = 0;
            for (Feature feature : features) total += feature.weightedValue(matrix, row);
            // A previous task gets a small nudge only while it stays in the same priority band.
            double bonus = previousScore > 0 && previousScore >= base && previousScore < base + 1
                    ? CONTINUE_BONUS : 0;
            double quality = totalWeight > 0 ? total / totalWeight : 0;
            return base + QUALITY_WEIGHT * quality * sectorPreference + bonus;
        }
    }
}
