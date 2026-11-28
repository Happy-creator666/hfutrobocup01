package hfutinvincible.tool.mediator;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonPolice;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.human.AgentTargetAreaRecord;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.HumanPositionRecord;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadRecord;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.misc.MeasureLengthTool;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.AmbulanceTeam;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PfMediatorTest {
    private static final int NOW = 20;

    @Test
    void workersAlreadyClearingTheSameTargetSplitByDistanceThenId() throws ReflectiveOperationException {
        Scenario scenario = new Scenario();
        scenario.claim(scenario.first, NOW - 1);
        scenario.claim(scenario.second, NOW - 1);
        scenario.updateClaims();

        assertTrue(scenario.firstDecision.isAllowed(scenario.target));
        assertFalse(scenario.secondDecision.isAllowed(scenario.target));

        scenario.move(scenario.second, scenario.nearer, NOW - 1);
        assertFalse(scenario.firstDecision.isAllowed(scenario.target));
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
    }

    @Test
    void newcomerTakesOverOnlyWhenItsDistanceAdvantageExceedsTheThreshold() throws ReflectiveOperationException {
        Scenario scenario = new Scenario();
        scenario.claim(scenario.first, NOW - 1);
        scenario.updateClaims();

        scenario.move(scenario.second, scenario.nearer, NOW - 1);
        assertFalse(scenario.secondDecision.isAllowed(scenario.target));

        scenario.move(scenario.second, scenario.target, NOW - 1);
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
    }

    @Test
    void claimsAndPositionsEachExpire() throws ReflectiveOperationException {
        Scenario scenario = new Scenario();
        scenario.claim(scenario.first, NOW - 5);
        scenario.move(scenario.first, scenario.farther, NOW - 5);
        scenario.updateClaims();
        assertFalse(scenario.secondDecision.isAllowed(scenario.target));

        scenario.claim(scenario.first, NOW - 6);
        scenario.updateClaims();
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));

        scenario.claim(scenario.first, NOW - 1);
        scenario.move(scenario.first, scenario.farther, NOW - 6);
        scenario.updateClaims();
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
    }

    @Test
    void inoperativePoliceDoNotBlockAReplacement() throws ReflectiveOperationException {
        Scenario scenario = new Scenario();
        scenario.claim(scenario.first, NOW - 1);
        scenario.updateClaims();
        assertFalse(scenario.secondDecision.isAllowed(scenario.target));

        scenario.first.setBuriedness(3);
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
        scenario.first.setBuriedness(0);

        scenario.first.setHP(0);
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
        scenario.first.setHP(10000);

        TimeToDeadRecord deceased = new TimeToDeadRecord();
        deceased.setTimeToDead(0);
        scenario.health.recordMap.put(scenario.first.getID(), deceased);
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
    }

    @Test
    void aCarriedPoliceOfficerDoesNotHoldAClearingSlot() throws ReflectiveOperationException {
        Scenario scenario = new Scenario();
        scenario.claim(scenario.first, NOW - 1);
        scenario.updateClaims();

        AmbulanceTeam vehicle = new AmbulanceTeam(new EntityID(99));
        scenario.world.addEntity(vehicle);
        scenario.move(scenario.first, vehicle.getID(), NOW - 1);
        assertFalse(scenario.firstDecision.isAllowed(scenario.target));
        assertTrue(scenario.secondDecision.isAllowed(scenario.target));
    }

    private static class Scenario {
        private final StandardWorldModel world = new StandardWorldModel();
        private final WorldInfo worldInfo = new WorldInfo(world);
        private final AgentTargetAreaTool targets = new AgentTargetAreaTool();
        private final HumanPositionTool positions = new HumanPositionTool();
        private final TimeToDeadTool health = new TimeToDeadTool();
        private final Road target = road(1, 300000);
        private final Road nearer = road(2, 100000);
        private final Road farther = road(3, 0);
        private final PoliceForce first = police(10);
        private final PoliceForce second = police(20);
        private final PfMediator firstDecision = mediator(first);
        private final PfMediator secondDecision = mediator(second);

        private Scenario() throws ReflectiveOperationException {
            setTargetToolField("agentInfo", firstDecision.agentInfo);
            setTargetToolField("worldInfo", worldInfo);
            setTargetToolField("messageTool", new MessageManageTool() {
                @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                    return List.of();
                }
            });
        }

        private void setTargetToolField(String name, Object value) throws ReflectiveOperationException {
            Field field = AgentTargetAreaTool.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(targets, value);
        }

        private Road road(int id, int x) {
            Road road = new Road(new EntityID(id));
            road.setX(x);
            road.setY(0);
            world.addEntity(road);
            return road;
        }

        private PoliceForce police(int id) {
            PoliceForce police = new PoliceForce(new EntityID(id));
            police.setHP(10000);
            police.setBuriedness(0);
            world.addEntity(police);
            move(police, farther, NOW - 1);
            return police;
        }

        private void move(PoliceForce police, Road road, int seenAt) {
            move(police, road.getID(), seenAt);
        }

        private void move(PoliceForce police, EntityID position, int seenAt) {
            police.setPosition(position);
            HumanPositionRecord record = new HumanPositionRecord();
            record.setHumanPosId(position);
            record.setLastUpdateTime(seenAt);
            positions.recordMap.put(police.getID(), record);
        }

        private void claim(PoliceForce police, int time) {
            AgentTargetAreaRecord record = new AgentTargetAreaRecord();
            record.setTargetAreaId(target.getID());
            record.setLastUpdateTime(time);
            targets.recordMap.put(police.getID(), record);
        }

        private void updateClaims() {
            targets.updateInfo(null);
        }

        private PfMediator mediator(PoliceForce police) {
            PfMediator mediator = new PfMediator();
            mediator.agentInfo = new AgentInfo(new PlatoonPolice(null, "test", false, false, null, null) {
                @Override public EntityID getID() { return police.getID(); }
            }, world);
            mediator.agentInfo.setTime(NOW);
            mediator.worldInfo = worldInfo;
            mediator.agentTargetAreaTool = targets;
            mediator.humanPositionTool = positions;
            mediator.timeToDeadTool = health;
            mediator.measureLengthTool = new MeasureLengthTool();
            return mediator;
        }
    }
}
