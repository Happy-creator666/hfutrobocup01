package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.misc.OptionsTool;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.StandardEntity;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.standard.messages.AKSpeak;
import rescuecore2.worldmodel.EntityID;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HelpOuchToolTest {
    private static final EntityID CALLER = new EntityID(10);
    private static final int RANGE = OptionsTool.HEARING_RANGE;

    @Test void distinctListeningPositionsRaiseOverlapAndOldCallsExpire() {
        Fixture fixture = new Fixture();
        fixture.hear(10, 0, true);
        fixture.hear(11, 0, true);
        assertEquals(1, fixture.hints.getHelpOuchCount(fixture.west.getID()));

        fixture.hear(12, RANGE, true);
        assertEquals(2, fixture.hints.getHelpOuchCount(fixture.middle.getID()));
        assertEquals(1, fixture.hints.getHelpOuchCount(fixture.west.getID()));
        assertEquals(1, fixture.hints.getHelpOuchCount(fixture.east.getID()));

        fixture.hear(19, RANGE, false);
        assertEquals(1, fixture.hints.getHelpOuchCount(fixture.middle.getID()));
        assertEquals(0, fixture.hints.getHelpOuchCount(fixture.west.getID()));
        fixture.hear(20, RANGE, false);
        assertEquals(0, fixture.hints.getHelpOuchCount(fixture.middle.getID()));
    }

    @Test void visitsClearOldHintsAndResolvedCallersStopContributing() {
        Fixture fixture = new Fixture();
        fixture.hear(10, 0, true);
        fixture.visits.put(fixture.middle.getID(), 11);
        fixture.hear(11, 0, false);
        assertEquals(0, fixture.hints.getHelpOuchCount(fixture.middle.getID()));
        fixture.hear(12, 0, true);
        assertEquals(1, fixture.hints.getHelpOuchCount(fixture.middle.getID()));

        fixture.knownCallPosition = fixture.middle.getID();
        fixture.hear(13, 0, false);
        assertEquals(0, fixture.hints.getHelpOuchCount(fixture.middle.getID()));
        assertEquals(0, fixture.hints.getHelpOuchCount(fixture.west.getID()));
    }

    private static final class Fixture {
        final Building west = building(1, -RANGE / 2);
        final Building middle = building(2, RANGE / 2);
        final Building east = building(3, RANGE + RANGE / 2);
        final Map<EntityID, Integer> visits = new HashMap<>();
        final HelpOuchTool hints = new HelpOuchTool();
        final AgentInfo agent;
        int x;
        EntityID knownCallPosition;

        Fixture() {
            var model = new StandardWorldModel();
            agent = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null), model) {
                @Override public double getX() { return x; }
                @Override public double getY() { return 0; }
            };
            hints.agentInfo = agent;
            hints.worldInfo = new WorldInfo(model) {
                @Override public Collection<StandardEntity> getObjectsInRange(int x, int y, int range) {
                    return List.of(west, middle, east);
                }
            };
            hints.humanPositionTool = new HumanPositionTool() {
                @Override public int getLastVisitTime(EntityID area) { return visits.getOrDefault(area, 0); }
                @Override public EntityID getPosition(EntityID id) { return knownCallPosition; }
                @Override public int getUpdateTime(EntityID id) { return agent.getTime(); }
            };
        }

        void hear(int time, int x, boolean call) {
            this.x = x;
            agent.setTime(time);
            agent.setHeard(call ? List.of(new AKSpeak(CALLER, time - 1, 0, "Help".getBytes(StandardCharsets.UTF_8)))
                    : List.of());
            hints.updateInfo(new MessageManager());
        }
    }

    private static Building building(int id, int x) {
        Building building = new Building(new EntityID(id));
        building.setX(x);
        building.setY(0);
        return building;
    }
}
