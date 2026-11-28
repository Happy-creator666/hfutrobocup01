package hfutinvincible.tool.edge;

import adf.core.agent.info.WorldInfo;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Edge;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AreaPassableCostRevisionTest {
    @Test void invalidatesCostOnNewBuildingDamageAndSupportsIsolatedEntranceNodes() {
        StandardWorldModel model = new StandardWorldModel();
        Building building = new Building(new EntityID(1));
        building.setEdges(List.of(new Edge(0, 0, 0, 4000, new EntityID(11)),
                new Edge(3000, 0, 3000, 4000, new EntityID(12))));
        model.addEntity(building);
        Road isolated = new Road(new EntityID(2));
        isolated.setEdges(List.of(new Edge(9000, 0, 9000, 4000, new EntityID(13))));
        model.addEntity(isolated);
        AreaPassableTool tool = new AreaPassableTool();
        tool.worldInfo = new WorldInfo(model);
        tool.logger = Logger.getLogger("area-passable-cost-revision-test");
        tool.preparate();

        long topology = tool.getRevision();
        long before = tool.getCostRevision();
        building.setBrokenness(0);
        long after = tool.getCostRevision();
        assertTrue(after > before);
        assertEquals(topology, tool.getRevision());
        building.setBrokenness(0);
        assertEquals(after, tool.getCostRevision());
        building.setBrokenness(10);
        assertTrue(tool.getCostRevision() > after);
        assertTrue(tool.getAdjacentEdges(tool.getHfutEdgesOf(isolated.getID()).get(0)).isEmpty());
    }
}
