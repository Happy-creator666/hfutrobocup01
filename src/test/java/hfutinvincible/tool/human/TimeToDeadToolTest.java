package hfutinvincible.tool.human;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.message.CvConditionMessage;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.misc.OptionsTool;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Civilian;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeToDeadToolTest {
    private static final class Scene {
        final StandardWorldModel model = new StandardWorldModel();
        final WorldInfo world = new WorldInfo(model);
        final AgentInfo agent = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null), model);
        final Building site = new Building(new EntityID(1));
        final Civilian victim = new Civilian(new EntityID(2));
        final EntityID id = victim.getID();
        final TimeToDeadTool estimates = new TimeToDeadTool();
        List<CvConditionMessage> messages = List.of();

        Scene() {
            victim.setPosition(site.getID());
            model.addEntity(site);
            model.addEntity(victim);
            estimates.agentInfo = agent;
            estimates.worldInfo = world;
            estimates.logger = Logger.getLogger("life-estimate-test");
            estimates.stuckInfoTool = new StuckInfoTool();
            estimates.messageManageTool = new MessageManageTool() {
                @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                    return messages.stream().filter(type::isInstance).map(type::cast).toList();
                }
            };
        }

        void update(int round, ChangeSet observed) {
            agent.setTime(round);
            world.setChanged(observed);
            estimates.updateInfo(null);
            messages = List.of();
        }

        ChangeSet health(int hp, int damage) {
            victim.setHP(hp);
            victim.setDamage(damage);
            ChangeSet observed = new ChangeSet();
            observed.addChange(victim, victim.getHPProperty());
            observed.addChange(victim, victim.getDamageProperty());
            return observed;
        }

        CvConditionMessage report(boolean radio, int life) {
            return new CvConditionMessage(radio, id, site, life, 1, StuckType.NOT_STUCK);
        }
    }

    @Test void positionOnlyAndMissingDamageKeepTheLastMeasurementAndItsRound() {
        Scene scene = new Scene();
        ChangeSet positionOnly = new ChangeSet();
        positionOnly.addChange(scene.victim, scene.victim.getPositionProperty());
        scene.update(10, positionOnly);
        assertNull(scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(-1, scene.estimates.getUpdateTime(scene.id));

        scene.update(11, scene.health(601, 100));
        assertEquals(7, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        scene.update(12, positionOnly);
        scene.victim.setHP(400);
        ChangeSet hpOnly = new ChangeSet();
        hpOnly.addChange(scene.victim, scene.victim.getHPProperty());
        scene.update(13, hpOnly);
        assertEquals(7, scene.estimates.getLatestTimeToDead(scene.id));
        assertEquals(5, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(11, scene.estimates.getUpdateTime(scene.id));
    }

    @Test void zeroHpIsAPermanentZeroEstimateWhileAnElapsedPredictionIsNegative() {
        Scene scene = new Scene();
        scene.update(10, scene.health(100, 50));
        scene.update(12, new ChangeSet());
        assertTrue(scene.estimates.getTimeToDeadNowEstimate(scene.id) < 0);

        scene.victim.setHP(0);
        ChangeSet zeroHpOnly = new ChangeSet();
        zeroHpOnly.addChange(scene.victim, scene.victim.getHPProperty());
        scene.update(13, zeroHpOnly);
        scene.update(16, new ChangeSet());
        assertEquals(0, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(13, scene.estimates.getUpdateTime(scene.id));
    }

    @Test void horizonReportPreservesConcreteMeasurementAndObservedZeroDamageCanReplaceIt() {
        Scene scene = new Scene();
        scene.messages = List.of(scene.report(true, OptionsTool.KERNEL_TIMESTEPS));
        scene.update(9, new ChangeSet());
        assertNull(scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(-1, scene.estimates.getUpdateTime(scene.id));

        scene.update(10, scene.health(1000, 100));
        scene.messages = List.of(scene.report(true, OptionsTool.KERNEL_TIMESTEPS));
        scene.update(13, new ChangeSet());
        assertEquals(7, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(10, scene.estimates.getUpdateTime(scene.id));

        scene.update(14, scene.health(1000, 0));
        assertEquals(OptionsTool.KERNEL_TIMESTEPS, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(14, scene.estimates.getUpdateTime(scene.id));
    }

    @Test void witnessWinsAgainstSameRoundReportAndRadioWinsVoice() {
        Scene scene = new Scene();
        scene.messages = List.of(scene.report(true, 8), scene.report(false, 3));
        scene.update(9, new ChangeSet());
        assertEquals(8, scene.estimates.getLatestTimeToDead(scene.id));
        assertEquals(InfoSource.FROM_RADIO, scene.estimates.getInfoSource(scene.id));

        scene.update(10, scene.health(800, 100));
        scene.messages = List.of(scene.report(true, 0));
        scene.update(11, new ChangeSet());
        assertEquals(7, scene.estimates.getTimeToDeadNowEstimate(scene.id));
        assertEquals(InfoSource.WITNESS, scene.estimates.getInfoSource(scene.id));
    }
}
