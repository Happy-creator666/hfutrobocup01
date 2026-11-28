package hfutinvincible.tool.executor;

import adf.core.agent.action.common.ActionMove;
import adf.core.agent.action.fire.ActionExtinguish;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Civilian;
import rescuecore2.standard.entities.Edge;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardEntity;
import rescuecore2.standard.entities.StandardEntityConstants.Fieryness;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class FireSuppressionToolTest {
    @Test
    void spraysAnObservedEarlyFireAtTheSmallerOfWaterInTankAndServerLimit() {
        Scene scene = new Scene();
        scene.self.setWater(600);
        assertTrue(scene.trySuppress());
        ActionExtinguish action = assertInstanceOf(ActionExtinguish.class, scene.context.getResultAction());
        assertEquals(scene.fire.getID(), action.getTarget());
        assertEquals(600, action.getPower());

        scene.self.setWater(2_000);
        assertTrue(scene.trySuppress());
        action = assertInstanceOf(ActionExtinguish.class, scene.context.getResultAction());
        assertEquals(1_000, action.getPower());
    }

    @Test
    void needsFreshOccupancyAndAnObservedEarlyFire() {
        Scene scene = new Scene();
        scene.reportTime = 10;
        assertFalse(scene.trySuppress());
        scene.reportTime = 20;
        scene.observed.clear();
        assertFalse(scene.trySuppress());
        scene.observed.add(scene.fire.getID());
        scene.fire.setFieryness(Fieryness.INFERNO.ordinal());
        assertFalse(scene.trySuppress());
        scene.fire.setFieryness(Fieryness.HEATING.ordinal());
        scene.self.setWater(0);
        assertFalse(scene.trySuppress());
        assertNull(scene.context.getResultAction());
    }

    @Test
    void yieldsToOnePreferredNearbyResponder() {
        Scene scene = new Scene();
        FireBrigade peer = scene.firefighter(99);
        scene.observed.add(peer.getID());
        assertFalse(scene.trySuppress());
        peer.setWater(0);
        assertTrue(scene.trySuppress());
    }

    @Test
    void approachesAReachableRoadInRangeThroughTheExecutorRouteCallback() {
        Scene scene = new Scene();
        scene.config.setIntValue("fire.extinguish.max-distance", 10_000);
        List<EntityID> path = List.of(scene.here.getID(), scene.stand.getID());

        assertTrue(scene.tool.trySuppress(scene.here, scene.observed, scene.context, road -> {
            assertEquals(scene.stand, road);
            scene.context.setResultAction(new ActionMove(path));
            scene.context.setTargetPath(path);
        }));
        ActionMove action = assertInstanceOf(ActionMove.class, scene.context.getResultAction());
        assertEquals(path, action.getPath());
        assertTrue(action.getUsePosition());
        assertEquals(scene.stand.getX(), action.getPosX());
        assertEquals(scene.stand.getY(), action.getPosY());
        assertEquals(scene.fire, scene.context.<Building>getTarget());
        assertEquals(path, scene.context.getTargetPath());

        scene.edgeCost = 1_000_000.0;
        assertFalse(scene.trySuppress());
    }

    private static final class Scene {
        final StandardWorldModel model = new StandardWorldModel();
        final Config config = new Config();
        final CalcContext context = new CalcContext();
        final Set<EntityID> observed = new HashSet<>();
        final FireSuppressionTool tool = new FireSuppressionTool();
        final Road here = place(new Road(new EntityID(1)), 0);
        final Road stand = place(new Road(new EntityID(2)), 11_000);
        final Building fire = place(new Building(new EntityID(3)), 20_000);
        final Building nextDoor = place(new Building(new EntityID(4)), 25_000);
        final FireBrigade self = firefighter(100);
        final Civilian victim = new Civilian(new EntityID(200));
        int reportTime = 20;
        Double edgeCost = 10_000.0;

        Scene() {
            stand.setBlockades(List.of());
            nextDoor.setFieryness(Fieryness.UNBURNT.ordinal());
            fire.setFieryness(Fieryness.HEATING.ordinal());
            self.setWater(2_000);
            victim.setPosition(nextDoor.getID());
            victim.setHP(8_000);
            model.addEntity(victim);
            observed.add(fire.getID());
            config.setIntValue("fire.extinguish.max-sum", 1_000);
            config.setIntValue("fire.extinguish.max-distance", 30_000);
            tool.scenarioInfo = new ScenarioInfo(config);
            tool.agentInfo = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null) {
                @Override public EntityID getID() { return self.getID(); }
                @Override public double getX() { return self.getX(); }
                @Override public double getY() { return self.getY(); }
            }, model);
            tool.agentInfo.setTime(20);
            tool.worldInfo = new WorldInfo(model) {
                @Override public Collection<StandardEntity> getObjectsInRange(StandardEntity from, int range) {
                    return model.getAllEntities();
                }
                @Override public Collection<StandardEntity> getObjectsInRange(int x, int y, int range) {
                    return model.getAllEntities();
                }
            };
            tool.positions = new HumanPositionTool() {
                @Override public Set<EntityID> getHumanIdsOnArea(EntityID area) {
                    return nextDoor.getID().equals(area) ? Set.of(victim.getID()) : Set.of();
                }
                @Override public EntityID getPosition(EntityID id) { return victim.getPosition(); }
                @Override public int getUpdateTime(EntityID id) { return reportTime; }
            };
            tool.claims = new AgentTargetAreaTool();
            tool.passability = new AreaPassableTool() {
                @Override public List<HFUTEdge> getHfutEdgesOf(EntityID area) {
                    return List.of(new HFUTEdge(new Edge(10_000, -100, 10_000, 100, here.getID())));
                }
            };
            tool.pathCosts = new InPartitionSearchPathTool() {
                @Override public Double getCost(HFUTEdge edge) { return edgeCost; }
            };
            tool.logger = Logger.getLogger("fire-suppression-test");
        }

        boolean trySuppress() {
            context.clear();
            return tool.trySuppress(here, observed, context, road -> fail("Unexpected approach for " + road));
        }

        <T extends Area> T place(T area, int x) {
            area.setX(x);
            area.setY(0);
            area.setEdges(List.of());
            model.addEntity(area);
            return area;
        }

        FireBrigade firefighter(int id) {
            FireBrigade firefighter = new FireBrigade(new EntityID(id));
            firefighter.setX(here.getX());
            firefighter.setY(here.getY());
            firefighter.setHP(8_000);
            firefighter.setBuriedness(0);
            firefighter.setPosition(here.getID());
            model.addEntity(firefighter);
            return firefighter;
        }
    }
}
