package hfutinvincible.tool.targetprovider;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.building.RefugeConditionTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.BuriednessTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.mediator.FbMediator;
import hfutinvincible.tool.partition.Partition;
import hfutinvincible.tool.partition.SinglePartition;
import hfutinvincible.tool.partition.StaticPartitionTool;
import hfutinvincible.tool.rescue.FireRescueDecisionTool;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FbTargetProviderTest {
    @Test
    void bonusRequiresASecondTimelyRescueAndASeparateAmbulance() {
        StandardWorldModel model = new StandardWorldModel();
        WorldInfo world = new WorldInfo(model);
        Road here = addArea(model, new Road(new EntityID(1)), 0);
        Building oneVictim = addArea(model, new Building(new EntityID(2)), 15_000);
        Building twoVictims = addArea(model, new Building(new EntityID(3)), 15_000);
        addArea(model, new Refuge(new EntityID(4)), 15_000);
        FireBrigade self = addHuman(model, new FireBrigade(new EntityID(100)), here, 0);
        addHuman(model, new AmbulanceTeam(new EntityID(101)), here, 0);
        AmbulanceTeam secondCar = addHuman(model, new AmbulanceTeam(new EntityID(102)), here, 0);
        addHuman(model, new Civilian(new EntityID(200)), oneVictim, 3);
        addHuman(model, new Civilian(new EntityID(201)), twoVictims, 3);
        Civilian secondVictim = addHuman(model, new Civilian(new EntityID(202)), twoVictims, 4);
        Map<EntityID, Integer> life = new HashMap<>();
        life.put(new EntityID(200), 14);
        life.put(new EntityID(201), 14);
        AgentInfo agent = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null) {
            @Override public EntityID getID() { return self.getID(); }
        }, model);
        agent.setTime(30);
        HumanPositionTool positions = new HumanPositionTool() {
            @Override public Area getMyPositionArea() { return here; }
            @Override public EntityID getPosition(EntityID id) { return ((Human) model.getEntity(id)).getPosition(); }
            @Override public Area getPositionArea(EntityID id) { return (Area) model.getEntity(getPosition(id)); }
            @Override public int getUpdateTime(EntityID id) { return agent.getTime(); }
            @Override public Set<EntityID> getHumanIdsOnArea(EntityID area) {
                return model.getAllEntities().stream().filter(Human.class::isInstance).map(Human.class::cast)
                        .filter(human -> area.equals(human.getPosition()))
                        .map(Human::getID).collect(Collectors.toSet());
            }
        };
        BuriednessTool burial = new BuriednessTool();
        TimeToDeadTool health = new TimeToDeadTool() {
            @Override public Integer getTimeToDeadNowEstimate(EntityID id) { return life.getOrDefault(id, 30); }
        };
        FireRescueDecisionTool decision = new FireRescueDecisionTool(agent, world, positions, health,
                burial, new AgentTargetAreaTool(), new RefugeConditionTool());
        FbTargetProvider provider = new FbTargetProvider();
        provider.worldInfo = world;
        provider.humanPositionTool = positions;
        provider.buriednessTool = burial;
        provider.areaPassableTool = new AreaPassableTool();
        provider.unavailableTargetTool = new UnavailableTargetTool() {
            @Override public boolean isUnavailable(EntityID area, UnavailableType... types) {
                return false;
            }
        };
        provider.fbMediator = new FbMediator() {
            @Override public FireRescueDecisionTool rescueDecision() { return decision; }
            @Override public boolean isAllowed(Area site, FireRescueDecisionTool.Candidate victim, double arrival) {
                return true;
            }
        };
        provider.staticPartitionTool = new StaticPartitionTool() {
            @Override public Partition<EntityID> getAssignedPartition() {
                return new SinglePartition<>(1, Set.of(oneVictim.getID(), twoVictims.getID()), oneVictim.getID());
            }
        };

        assertEquals(twoVictims, provider.getSortedTargets().get(0).building());
        secondCar.setHP(0);
        agent.setTime(31);
        assertEquals(oneVictim, provider.getSortedTargets().get(0).building());

        secondCar.setHP(6000);
        life.put(secondVictim.getID(), 16);
        agent.setTime(32);
        assertEquals(oneVictim, provider.getSortedTargets().get(0).building());
    }

    private static <T extends Human> T addHuman(StandardWorldModel model, T human, Area area, int buriedness) {
        human.setPosition(area.getID());
        human.setHP(6000);
        human.setBuriedness(buriedness);
        model.addEntity(human);
        return human;
    }

    private static <T extends Area> T addArea(StandardWorldModel model, T area, int x) {
        area.setX(x);
        area.setY(0);
        area.setEdges(List.of());
        model.addEntity(area);
        return area;
    }
}
