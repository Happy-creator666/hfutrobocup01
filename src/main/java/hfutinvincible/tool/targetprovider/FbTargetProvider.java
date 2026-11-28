package hfutinvincible.tool.targetprovider;

import adf.core.agent.info.WorldInfo;
import hfutinvincible.Tuple2;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.human.BuriednessTool;
import hfutinvincible.tool.human.HelpOuchTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.mediator.FbMediator;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.partition.Partition;
import hfutinvincible.tool.partition.StaticPartitionTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Candidate;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Priority;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import java.util.*;

@HfutTool
@AgentType({FireBrigade.class})
public class FbTargetProvider implements TargetProvider<Area>, LifeCycle {
    public record ScoredTarget(Building building, double score, double arrival, List<Candidate> victims) {
        public Tuple2<Area, Double> displayScore() {
            return Tuple2.of(building, score);
        }
    }

    private static final Comparator<ScoredTarget> BY_SCORE = Comparator.comparingDouble(ScoredTarget::score)
            .reversed().thenComparingInt(target -> target.building().getID().getValue());
    private static final int FOLLOW_UP_BUILDINGS = 8;
    private static final double FOLLOW_UP_DISCOUNT = 0.8;

    @Autowired WorldInfo worldInfo;
    @Autowired StaticPartitionTool staticPartitionTool;
    @Autowired UnavailableTargetTool unavailableTargetTool;
    @Autowired BuriednessTool buriednessTool;
    @Autowired HumanPositionTool humanPositionTool;
    @Autowired HelpOuchTool helpOuchTool;
    @Autowired AreaPassableTool areaPassableTool;
    @Autowired InPartitionSearchPathTool inPartitionSearchPathTool;
    @Autowired FbMediator fbMediator;

    private final Params params = new Params("FbTargetProvider");
    private final Params ambulanceParams = new Params("AmbulanceDecisionTool");

    @Override
    public List<Tuple2<Area, Double>> getSortedCandidatesAndScores() {
        return getSortedTargets().stream().map(ScoredTarget::displayScore).toList();
    }

    public List<ScoredTarget> getSortedTargets() {
        Area here = humanPositionTool.getMyPositionArea();
        Partition<EntityID> assigned = staticPartitionTool.getAssignedPartition();
        FireRescueDecisionTool decision = fbMediator.rescueDecision();
        Set<EntityID> candidateIds = new HashSet<>();
        assigned.getElements().forEach(candidateIds::add);
        buriednessTool.getBuriedHumanIds()
                .map(humanPositionTool::getPositionAreaId)
                .filter(Objects::nonNull)
                .forEach(candidateIds::add);
        worldInfo.getEntitiesOfType(StandardEntityURN.CIVILIAN).stream()
                .map(StandardEntity::getID)
                .map(humanPositionTool::getPositionAreaId)
                .filter(Objects::nonNull)
                .distinct()
                .filter(id -> !candidateIds.contains(id))
                .map(worldInfo::getEntity)
                .filter(Building.class::isInstance)
                .map(Building.class::cast)
                .filter(building -> estimatedArrival(here, building, decision) < params.getInt("buriedHumanConsiderRange", 10))
                .map(Building::getID)
                .forEach(candidateIds::add);

        List<ScoredTarget> scores = new ArrayList<>();
        for (EntityID id : candidateIds) {
            if (!(worldInfo.getEntity(id) instanceof Building building) || !available(here, building)) continue;
            double arrival = estimatedArrival(here, building, decision);
            addScore(scores, building, arrival, assigned, decision);
        }

        if (scores.size() < params.getInt("enoughTargetsThreshold", 50)) {
            int maxRadius = params.getInt("additionalCandidatesMaxRadius", 20);
            for (StandardEntity entity : worldInfo.getEntitiesOfType(StandardEntityURN.BUILDING)) {
                if (!(entity instanceof Building building) || candidateIds.contains(building.getID())
                        || !available(here, building)) continue;
                double arrival = estimatedArrival(here, building, decision);
                if (arrival < maxRadius) addScore(scores, building, arrival, assigned, decision);
            }
        }

        scores.sort(BY_SCORE);
        int checked = 0;
        for (int i = 0; i < scores.size() && checked < FOLLOW_UP_BUILDINGS; i++) {
            ScoredTarget target = scores.get(i);
            if (target.victims().size() < 2) continue;
            Candidate first = target.victims().get(0);
            if (first.priority() != Priority.FEASIBLE || first.reinforcement() != null
                    || !first.peerArrivals().isEmpty()) continue;
            checked++;
            if (canRescueNext(target, first, decision)) {
                scores.set(i, new ScoredTarget(target.building(), rescueScore(first, FOLLOW_UP_DISCOUNT),
                        target.arrival(), target.victims()));
            }
        }
        scores.sort(BY_SCORE);
        return scores;
    }

    private boolean available(Area here, Building building) {
        return !building.equals(here) && !(building instanceof Refuge)
                && !unavailableTargetTool.isUnavailable(building.getID(), UnavailableType.block, UnavailableType.noBuried);
    }

    private double estimatedArrival(Area here, Building target, FireRescueDecisionTool decision) {
        List<HFUTEdge> edges = areaPassableTool.getHfutEdgesOf(target.getID());
        if (edges != null) {
            double bestCost = edges.stream().map(inPartitionSearchPathTool::getCost).filter(Objects::nonNull)
                    .mapToDouble(Double::doubleValue).min().orElse(Double.POSITIVE_INFINITY);
            if (Double.isFinite(bestCost)) {
                return Math.max(1, Math.ceil(bestCost / Math.max(1, OptionsTool.MOVING_DISTANCE)
                        * ambulanceParams.getDouble("travelTimeFactor", 1.3)));
            }
        }
        return decision.arrival(here, target);
    }

    private void addScore(List<ScoredTarget> scores, Building building, double arrival,
                          Partition<EntityID> assigned, FireRescueDecisionTool decision) {
        List<Human> buried = decision.knownBuried(building);
        if (!buried.isEmpty()) {
            List<Candidate> ranked = decision.rank(building, arrival, buried).stream()
                    .filter(victim -> fbMediator.isAllowed(building, victim, arrival)).toList();
            if (!ranked.isEmpty()) {
                scores.add(new ScoredTarget(building, rescueScore(ranked.get(0), 1), arrival, ranked));
            }
            return;
        }

        double helpCalls = Math.max(0, helpOuchTool.getHelpOuchCount(building.getID()));
        double sectorPreference = assigned.contains(building.getID()) ? 1 : 0.75;
        double explorationScore = 0.5 * (1 / (1 + arrival) + helpCalls / (1 + helpCalls)) * sectorPreference;
        scores.add(new ScoredTarget(building, explorationScore, arrival, List.of()));
    }

    private boolean canRescueNext(ScoredTarget target, Candidate first, FireRescueDecisionTool decision) {
        List<Human> remaining = target.victims().subList(1, target.victims().size()).stream()
                .map(victim -> (Human) worldInfo.getEntity(victim.id())).toList();
        return decision.rank(target.building(), first.release(), remaining, first.ambulance()).stream()
                .anyMatch(victim -> victim.priority() == Priority.FEASIBLE && victim.reinforcement() == null
                        && victim.peerArrivals().isEmpty());
    }

    private static double rescueScore(Candidate first, double costFactor) {
        int priorityScore = switch (first.priority()) {
            case FEASIBLE -> 3;
            case UNCONFIRMED -> 2;
            case LATE -> 1;
        };
        return priorityScore + 1 / (1 + first.score() * costFactor);
    }
}

