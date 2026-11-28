package hfutinvincible.tool.mediator;

import adf.core.agent.action.fire.ActionRescue;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.building.RefugeConditionTool;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.BuriednessTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Candidate;
import hfutinvincible.tool.rescue.RescuePolicy;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.Human;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@HfutTool
@AgentType({FireBrigade.class})
public class FbMediator implements LifeCycle, Mediator<Area> {
    private static final int MINIMUM_ROUNDS_SAVED = 2;

    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired AgentTargetAreaTool agentTargetAreaTool;
    @Autowired HumanPositionTool humanPositionTool;
    @Autowired TimeToDeadTool timeToDeadTool;
    @Autowired BuriednessTool buriednessTool;
    @Autowired RefugeConditionTool refugeConditionTool;

    private final Params params = new Params("FbMediator");
    private FireRescueDecisionTool rescueDecision;

    public FireRescueDecisionTool rescueDecision() {
        if (rescueDecision == null) {
            rescueDecision = new FireRescueDecisionTool(agentInfo, worldInfo, humanPositionTool,
                    timeToDeadTool, buriednessTool, agentTargetAreaTool, refugeConditionTool);
        }
        return rescueDecision;
    }

    @Override
    public boolean isAllowed(@Nonnull Area target) {
        FireRescueDecisionTool decision = rescueDecision();
        double arrival = decision.myArrival(target);
        List<Human> buried = decision.knownBuried(target);
        if (!buried.isEmpty()) {
            return decision.rank(target, arrival, buried).stream()
                    .anyMatch(victim -> isAllowed(target, victim, arrival));
        }
        return mayExplore(target, arrival);
    }

    public boolean mayExplore(Area target, double arrival) {
        // With no known work in the area, the earliest available firefighter explores it.
        Map<EntityID, Double> arrivals = rescueDecision().fireArrivals(target, null, true);
        arrivals.put(agentInfo.getID(), arrival);
        return selectCrew(arrivals, 1, Double.POSITIVE_INFINITY, 1).contains(agentInfo.getID());
    }

    public boolean isAllowed(Area target, Candidate victim) {
        return isAllowed(target, victim, rescueDecision().myArrival(target));
    }

    public boolean isAllowed(Area target, Candidate victim, double arrival) {
        int maxWorkers = Math.max(1, params.getInt("tooManyFbSelectHere", 10));
        Map<EntityID, Double> arrivals = new HashMap<>(victim.peerArrivals());
        arrivals.put(agentInfo.getID(), arrival);
        Set<EntityID> digging = agentTargetAreaTool.getFirefightersRescuing(target.getID(), victim.id(), agentInfo.getTime());
        if (arrival == 0 && agentInfo.getExecutedAction(-1) instanceof ActionRescue rescue
                && victim.id().equals(rescue.getTarget())) {
            digging.add(agentInfo.getID());
        }
        return selectCrew(arrivals, victim.buriedness(), victim.latestDigCompletion(), maxWorkers, digging)
                .contains(agentInfo.getID());
    }

    static List<EntityID> selectCrew(Map<EntityID, Double> arrivals, int work, double deadline, int maxWorkers) {
        return selectCrew(arrivals, work, deadline, maxWorkers, Set.of());
    }

    static List<EntityID> selectCrew(Map<EntityID, Double> arrivals, int work, double deadline, int maxWorkers,
                                     Set<EntityID> digging) {
        if (work <= 0) return List.of();
        List<Map.Entry<EntityID, Double>> ordered = arrivals.entrySet().stream()
                .filter(entry -> Double.isFinite(entry.getValue()) && entry.getValue() >= 0)
                .sorted(Comparator.comparingDouble(Map.Entry<EntityID, Double>::getValue)
                        .thenComparing(entry -> !digging.contains(entry.getKey()))
                        .thenComparingInt(entry -> entry.getKey().getValue()))
                .limit(Math.max(1, maxWorkers))
                .toList();
        if (ordered.isEmpty()) return List.of();

        List<Double> startTimes = new ArrayList<>();
        int usefulCrewSize = 0;
        int deadlineCrewSize = 0;
        double usefulCompletion = Double.POSITIVE_INFINITY;
        for (Map.Entry<EntityID, Double> worker : ordered) {
            startTimes.add(worker.getValue());
            double completion = RescuePolicy.diggingCompletion(work, startTimes);
            if (deadlineCrewSize == 0 && completion <= deadline) {
                deadlineCrewSize = startTimes.size();
            }
            if (completion <= usefulCompletion - MINIMUM_ROUNDS_SAVED) {
                usefulCrewSize = startTimes.size();
                usefulCompletion = completion;
            }
        }

        // Keep the earliest worker. Add nearby workers when the team saves meaningful time,
        // or when the additional workers are needed to meet the victim's deadline.
        int count = Math.max(1, Math.max(usefulCrewSize, deadlineCrewSize));
        return ordered.subList(0, count).stream().map(Map.Entry::getKey).toList();
    }
}
