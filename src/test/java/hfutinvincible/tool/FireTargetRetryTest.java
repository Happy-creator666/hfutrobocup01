package hfutinvincible.tool;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.message.UnavailableMessage;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.human.BuriednessTool;
import hfutinvincible.tool.human.HumanPositionTool;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FireTargetRetryTest {
    private static final class Scene {
        final StandardWorldModel model = new StandardWorldModel();
        final FireBrigade firefighter = new FireBrigade(new EntityID(1));
        final Road road = new Road(new EntityID(2));
        final Road otherRoad = new Road(new EntityID(3));
        final EntityID site = new EntityID(4);
        final EntityID otherSite = new EntityID(5);
        final Civilian victim = new Civilian(new EntityID(6));
        final AgentInfo agent = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null) {
            @Override public EntityID getID() { return firefighter.getID(); }
        }, model);
        final WorldInfo world = new WorldInfo(model);
        final UnavailableTargetTool targets = new UnavailableTargetTool();
        List<UnavailableMessage> messages = List.of();
        int burialTime = -1;

        Scene() {
            model.addEntity(firefighter);
            model.addEntity(road);
            model.addEntity(otherRoad);
            victim.setHP(6000);
            model.addEntity(victim);
            agent.setTime(30);
            targets.worldInfo = world;
            targets.agentInfo = agent;
            targets.logger = Logger.getLogger("fire-target-retry");
            targets.areaPassableTool = new AreaPassableTool();
            targets.messageTool = new MessageManageTool() {
                @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                    return messages.stream().filter(type::isInstance).map(type::cast).toList();
                }
            };
            targets.buriednessTool = new BuriednessTool() {
                @Override public Stream<EntityID> getBuriedHumanIds() {
                    return burialTime < 0 ? Stream.empty() : Stream.of(victim.getID());
                }
                @Override public int getUpdateTime(EntityID humanId) { return burialTime; }
            };
            targets.humanPositionTool = new HumanPositionTool() {
                @Override public EntityID getPositionAreaId(EntityID humanId) { return site; }
            };
        }

        void next(ChangeSet changed) {
            agent.setTime(agent.getTime() + 1);
            world.setChanged(changed);
            targets.updateInfo(null);
            messages = List.of();
        }
    }

    @Test void peerEmptyBuildingReportExpiresWithoutBecomingALocalObservation() {
        Scene scene = new Scene();
        scene.messages = List.of(new UnavailableMessage(true, scene.site, UnavailableType.noBuried));
        scene.next(new ChangeSet());
        assertTrue(scene.targets.isUnavailable(scene.site, UnavailableType.noBuried));
        assertFalse(scene.targets.observedNoBuriedThisCycle(scene.site));

        int duration = new Params("FbExecutor").getInt("waitForNoBuried", 10);
        for (int i = 0; i < duration; i++) scene.next(new ChangeSet());
        assertFalse(scene.targets.isUnavailable(scene.site, UnavailableType.noBuried));
    }

    @Test void newerBurialReportReopensAnEmptyBuildingBeforeTheWaitExpires() {
        Scene scene = new Scene();
        scene.burialTime = scene.agent.getTime() - 2;
        scene.targets.setUnavailableAndWait(scene.site, UnavailableType.noBuried, 10, true);
        assertTrue(scene.targets.observedNoBuriedThisCycle(scene.site));
        scene.next(new ChangeSet());
        assertTrue(scene.targets.isUnavailable(scene.site, UnavailableType.noBuried));

        scene.burialTime = scene.agent.getTime();
        scene.next(new ChangeSet());
        assertFalse(scene.targets.isUnavailable(scene.site, UnavailableType.noBuried));
    }

    @Test void clearingOneRoadReopensOnlyTheTargetThatUsedIt() {
        Scene scene = new Scene();
        scene.targets.waitForFireTargetAccess(scene.site, scene.road.getID(), 10);
        scene.targets.waitForFireTargetAccess(scene.otherSite, scene.otherRoad.getID(), 10);

        scene.road.setBlockades(List.of());
        ChangeSet change = new ChangeSet();
        change.addChange(scene.road, scene.road.getBlockadesProperty());
        scene.next(change);
        assertFalse(scene.targets.isUnavailable(scene.site, UnavailableType.block));
        assertTrue(scene.targets.isUnavailable(scene.otherSite, UnavailableType.block));
    }
}
