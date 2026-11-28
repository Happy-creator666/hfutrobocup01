package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.communication.standard.bundle.information.MessageFireBrigade;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.tool.comm.MessageManageTool;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Civilian;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class FireRescueClaimTest {
    @Test
    void updatesVictimFromStandardRescueReportAndExpiresDroppedReport() {
        StandardWorldModel world = new StandardWorldModel();
        Building site = new Building(new EntityID(1));
        FireBrigade responder = new FireBrigade(new EntityID(100));
        Civilian first = new Civilian(new EntityID(200));
        Civilian second = new Civilian(new EntityID(201));
        responder.setHP(10000);
        responder.setBuriedness(0);
        responder.setPosition(site.getID());
        List.of(site, responder, first, second).forEach(world::addEntity);

        AgentTargetAreaTool targets = new AgentTargetAreaTool();
        targets.agentInfo = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null), world);
        targets.worldInfo = new WorldInfo(world);
        List<MessageFireBrigade> inbox = new ArrayList<>();
        targets.messageTool = new MessageManageTool() {
            @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                return inbox.stream().filter(type::isInstance).map(type::cast).toList();
            }
        };
        MessageManager messages = new MessageManager();

        targets.agentInfo.setTime(20);
        inbox.add(new MessageFireBrigade(true, responder, MessageFireBrigade.ACTION_RESCUE, first.getID()));
        targets.updateInfo(messages);
        assertEquals(Set.of(responder.getID()), targets.getFirefightersRescuing(site.getID(), first.getID(), 20));

        targets.agentInfo.setTime(21);
        inbox.clear();
        inbox.add(new MessageFireBrigade(false, responder, MessageFireBrigade.ACTION_RESCUE, second.getID()));
        targets.updateInfo(messages);
        assertEquals(Set.of(), targets.getFirefightersRescuing(site.getID(), first.getID(), 21));
        assertEquals(Set.of(responder.getID()), targets.getFirefightersRescuing(site.getID(), second.getID(), 22));

        AgentTargetAreaRecord otherArea = new AgentTargetAreaRecord();
        otherArea.setLastUpdateTime(21);
        otherArea.setTargetAreaId(new EntityID(2));
        targets.recordMap.put(responder.getID(), otherArea);
        assertNull(targets.getFireRescueClaim(responder.getID(), 22));
        targets.recordMap.clear();
        assertNull(targets.getFireRescueClaim(responder.getID(), 23));
    }
}
