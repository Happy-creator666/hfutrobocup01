package hfutinvincible.tool.mediator;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Candidate;
import hfutinvincible.tool.rescue.FireRescueDecisionTool.Priority;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FbMediatorTest {
    @Test
    void smallestIdKeepsTheJobWhenOneWorkerCanFinishItImmediately() {
        EntityID first = new EntityID(10);
        EntityID second = new EntityID(20);
        Map<EntityID, Double> arrivals = Map.of(second, 0.0, first, 0.0);

        assertEquals(List.of(first), FbMediator.selectCrew(arrivals, 1, 5, 10));
    }

    @Test
    void deadlineCriticalHelperJoinsEvenWhenTheLastRoundSavedIsSmall() {
        EntityID first = new EntityID(10);
        EntityID second = new EntityID(20);
        EntityID third = new EntityID(30);
        Map<EntityID, Double> arrivals = Map.of(first, 0.0, second, 0.0, third, 0.0);

        assertEquals(List.of(first, second), FbMediator.selectCrew(arrivals, 6, 10, 10));
        assertEquals(List.of(first, second, third), FbMediator.selectCrew(arrivals, 6, 2, 10));
    }

    @Test
    void aWorkerArrivingAfterCompletionIsFreeForOtherTasks() {
        EntityID onSite = new EntityID(20);
        EntityID tooFar = new EntityID(10);
        Map<EntityID, Double> arrivals = Map.of(onSite, 0.0, tooFar, 7.0);

        assertEquals(List.of(onSite), FbMediator.selectCrew(arrivals, 6, 20, 10));
    }

    @Test
    void alreadyDiggingWorkerKeepsOnePersonTaskWhenAnotherWorkerIsAlsoOnSite() {
        EntityID newcomer = new EntityID(10);
        EntityID digging = new EntityID(20);
        Map<EntityID, Double> arrivals = Map.of(newcomer, 0.0, digging, 0.0);

        assertEquals(List.of(digging), FbMediator.selectCrew(arrivals, 1, 5, 10, Set.of(digging)));
    }

    @Test
    void rescueAssignmentUsesTheArrivalFromBuildingRanking() {
        EntityID self = new EntityID(10);
        EntityID teammate = new EntityID(20);
        Building target = new Building(new EntityID(30));
        var mediator = new FbMediator();
        mediator.agentInfo = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null) {
            @Override public EntityID getID() { return self; }
        }, new StandardWorldModel());
        mediator.agentTargetAreaTool = new AgentTargetAreaTool();
        var victim = new Candidate(new EntityID(40), 1, 10, 1, Map.of(teammate, 2.0), null,
                3, 5, null, Priority.FEASIBLE);

        assertTrue(mediator.isAllowed(target, victim, 1));
        assertFalse(mediator.isAllowed(target, victim, 6));
    }
}
