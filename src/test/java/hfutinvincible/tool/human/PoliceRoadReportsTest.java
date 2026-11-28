package hfutinvincible.tool.human;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonPolice;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.message.TargetBlockMessage;
import hfutinvincible.message.TargetPathMessage;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.SearchPathTool;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PoliceRoadReportsTest {
    @Test
    void reportsWithTheSameEndpointsReuseASearchAndExpireIndividually() {
        Scene scene = new Scene();
        scene.inbox.add(new TargetBlockMessage(true, scene.first.getID(), scene.from.getID(), scene.to.getID()));
        scene.inbox.add(new TargetBlockMessage(false, scene.second.getID(), scene.from.getID(), scene.to.getID()));
        scene.blocks.updateInfo(null);
        assertEquals(1, scene.searches);
        assertEquals(Set.of(scene.road.getID()), scene.blocks.getBlockedAreaIds());
        assertEquals(Set.of(scene.first.getID(), scene.second.getID()), scene.blocks.getBlockedAgentIdsBy(scene.road.getID()));

        scene.inbox.remove(1);
        scene.agent.setTime(11);
        scene.blocks.updateInfo(null);
        scene.inbox.clear();
        int lifetime = new Params("TargetBlockTool").getInt("requestLifetime", 6);
        scene.agent.setTime(10 + lifetime);
        scene.blocks.updateInfo(null);
        assertEquals(Set.of(scene.first.getID()), scene.blocks.getBlockedAgentIdsBy(scene.road.getID()));

        scene.agent.setTime(11 + lifetime);
        scene.blocks.updateInfo(null);
        assertTrue(scene.blocks.getBlockedAreaIds().isEmpty());
    }

    @Test
    void openedRoadDisappearsBeforeTheRequestExpires() {
        Scene scene = new Scene();
        scene.inbox.add(new TargetBlockMessage(true, scene.first.getID(), scene.from.getID(), scene.to.getID()));
        scene.blocks.updateInfo(null);
        scene.agent.setTime(11);
        scene.blocked = false;
        scene.blocks.updateInfo(null);
        assertTrue(scene.blocks.getBlockedAreaIds().isEmpty());
    }

    @Test
    void overlappingPolicePathsRemainCoveredWhenOneOfficerReleasesTheTask() {
        Scene scene = new Scene();
        PoliceForce firstOfficer = scene.add(new PoliceForce(new EntityID(106)));
        PoliceForce secondOfficer = scene.add(new PoliceForce(new EntityID(107)));
        AgentTargetPathTool paths = new AgentTargetPathTool();
        paths.agentInfo = scene.agent;
        paths.worldInfo = scene.world;
        paths.messageManageTool = scene.messages;
        paths.agentTargetAreaTool = new AgentTargetAreaTool();
        scene.inbox.add(new TargetPathMessage(firstOfficer.getID(), List.of(scene.from.getID(), scene.road.getID())));
        scene.inbox.add(new TargetPathMessage(secondOfficer.getID(), List.of(scene.road.getID())));
        scene.inbox.add(new TargetPathMessage(scene.first.getID(), List.of(scene.to.getID())));
        paths.updateInfo(null);
        assertEquals(Set.of(scene.from.getID(), scene.road.getID()), paths.getAreasOnOtherPfCleanPaths());

        scene.inbox.clear();
        AgentTargetAreaRecord released = new AgentTargetAreaRecord();
        released.setLastUpdateTime(10);
        paths.agentTargetAreaTool.recordMap.put(firstOfficer.getID(), released);
        scene.agent.setTime(11);
        paths.updateInfo(null);
        assertEquals(Set.of(scene.road.getID()), paths.getAreasOnOtherPfCleanPaths());

        scene.agent.setTime(15);
        paths.updateInfo(null);
        assertTrue(paths.getAreasOnOtherPfCleanPaths().isEmpty());
    }

    private static final class Scene {
        private final StandardWorldModel model = new StandardWorldModel();
        private final WorldInfo world = new WorldInfo(model);
        private final Road from = add(new Road(new EntityID(1)));
        private final Road road = add(new Road(new EntityID(2)));
        private final Road to = add(new Road(new EntityID(3)));
        private final PoliceForce self = add(new PoliceForce(new EntityID(100)));
        private final FireBrigade first = add(new FireBrigade(new EntityID(101)));
        private final AmbulanceTeam second = add(new AmbulanceTeam(new EntityID(102)));
        private final AgentInfo agent = new AgentInfo(new PlatoonPolice(null, "test", false, false, null, null) {
            @Override public EntityID getID() { return self.getID(); }
        }, model);
        private final List<CommunicationMessage> inbox = new ArrayList<>();
        private final MessageManageTool messages = new MessageManageTool() {
            @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                return inbox.stream().filter(type::isInstance).map(type::cast).toList();
            }
        };
        private final TargetBlockTool blocks = new TargetBlockTool();
        private int searches;
        private boolean blocked = true;

        private Scene() {
            agent.setTime(10);
            world.setChanged(new ChangeSet());
            addEdge(from, road);
            addEdge(road, to);
            blocks.agentInfo = agent;
            blocks.worldInfo = world;
            blocks.messageTool = messages;
            blocks.humanPositionTool = new HumanPositionTool();
            blocks.areaPassableTool = new AreaPassableTool() {
                @Override public double getImpassableRatio(EntityID id) {
                    return blocked && id.equals(road.getID()) ? 1 : 0;
                }
            };
            blocks.searchPathTool = new SearchPathTool() {
                @Override public SearchPathTool setFromAndTo(Area from, Area to) { return this; }
                @Override public SearchPathTool ignoreBlockades() { return this; }
                @Override public SearchPathTool calc(int maxExpansions, long deadline) {
                    searches++;
                    return this;
                }
                @Override public Path getAreaPath() { return new Path(List.of(from, road, to)); }
            };
        }

        private static void addEdge(Area from, Area to) {
            from.setEdges(List.of(new Edge(0, 0, 0, 10, to.getID())));
        }

        private <T extends StandardEntity> T add(T entity) {
            if (entity instanceof Area area) {
                area.setEdges(List.of());
                area.setX(area.getID().getValue() * 100);
                area.setY(0);
            }
            model.addEntity(entity);
            return entity;
        }
    }
}
