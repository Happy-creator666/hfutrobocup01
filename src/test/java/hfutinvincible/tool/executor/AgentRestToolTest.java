package hfutinvincible.tool.executor;

import adf.core.agent.action.ambulance.ActionUnload;
import adf.core.agent.action.common.ActionRest;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.platoon.PlatoonAmbulance;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.human.HumanPositionTool;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.AmbulanceTeam;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Civilian;
import rescuecore2.standard.entities.Refuge;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class AgentRestToolTest {
    @Test void injuredAmbulanceUnloadsBeforeRestingAtRefuge() {
        var model = new StandardWorldModel();
        var refuge = new Refuge(new EntityID(1));
        var ambulance = new AmbulanceTeam(new EntityID(2));
        var passenger = new Civilian(new EntityID(3));
        model.addEntity(refuge);
        model.addEntity(ambulance);
        model.addEntity(passenger);
        ambulance.setPosition(refuge.getID());
        ambulance.setHP(6000);
        ambulance.setDamage(100);
        ambulance.setBuriedness(0);
        passenger.setPosition(ambulance.getID());
        var agent = new AgentInfo(new PlatoonAmbulance(null, "test", false, false, null, null) {
            @Override public EntityID getID() { return ambulance.getID(); }
        }, model);
        agent.setTime(40);
        var config = new Config();
        config.setIntValue("kernel.agents.ignoreuntil", 3);

        var tool = new AgentRestTool();
        tool.agentInfo = agent;
        tool.scenarioInfo = new ScenarioInfo(config);
        tool.humanPositionTool = new HumanPositionTool() {
            @Override public Area getMyPositionArea() { return refuge; }
        };

        var arrival = new CalcContext();
        tool.calc(arrival);
        assertInstanceOf(ActionUnload.class, arrival.getResultAction());

        passenger.setPosition(refuge.getID());
        agent.setTime(41);
        var afterUnload = new CalcContext();
        tool.calc(afterUnload);
        assertInstanceOf(ActionRest.class, afterUnload.getResultAction());
    }
}
