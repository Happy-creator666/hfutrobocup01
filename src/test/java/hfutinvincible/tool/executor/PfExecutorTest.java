package hfutinvincible.tool.executor;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonPolice;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.criterion.ColumnIndexedDoubleMatrix;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.StuckInfoTool;
import hfutinvincible.tool.mediator.PfMediator;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.SearchPathTool;
import hfutinvincible.tool.targetprovider.PfTargetProvider;
import org.jblas.DoubleMatrix;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PfExecutorTest {
    @Test
    void lostAndDeferredTargetsAreNeitherPublishedNorMarkedExhausted() {
        Road here = new Road(new EntityID(1));
        Road assignedToPeer = new Road(new EntityID(2));
        Road deferred = new Road(new EntityID(3));
        Road exhausted = new Road(new EntityID(4));
        Config config = new Config();
        config.setIntValue("kernel.agents.ignoreuntil", 0);
        StandardWorldModel model = new StandardWorldModel();
        PfExecutor executor = new PfExecutor();
        executor.agentInfo = new AgentInfo(new PlatoonPolice(null, "test", false, false, null, null), model) {
            @Override public double getX() { return 0; }
            @Override public double getY() { return 0; }
            @Override public long getThinkTimeMillis() { return 0; }
        };
        executor.agentInfo.setTime(10);
        executor.scenarioInfo = new ScenarioInfo(config);
        executor.worldInfo = new WorldInfo(model);
        executor.worldInfo.setChanged(new ChangeSet());
        executor.areaPassableTool = new AreaPassableTool();
        executor.humanPositionTool = new HumanPositionTool() {
            @Override public Area getMyPositionArea() { return here; }
        };
        executor.stuckInfoTool = new StuckInfoTool() {
            @Override public Stream<EntityID> getStuckHumanIds(int timeLimit) { return Stream.empty(); }
        };
        executor.targetProvider = new PfTargetProvider() {
            { setCriteria(); }
            @Override protected List<Area> generateCandidates() { return List.of(assignedToPeer, deferred, exhausted); }
            @Override protected DoubleMatrix evaluate(ColumnIndexedDoubleMatrix matrix) {
                return new DoubleMatrix(new double[]{3, 2, 1});
            }
        };
        executor.pfMediator = new PfMediator() {
            @Override public boolean isAllowed(Area target) { return !target.equals(assignedToPeer); }
        };
        executor.unavailableTargetTool = new UnavailableTargetTool();
        List<Area> searched = new ArrayList<>();
        executor.searchPathTool = new SearchPathTool() {
            private Area target;
            @Override public SearchPathTool setFromAndTo(Area from, Area to) {
                target = to;
                return this;
            }
            @Override public SearchPathTool ignoreBlockades() { return this; }
            @Override public SearchPathTool calc(int expansions, long deadline) {
                assertTrue(expansions > 0 && expansions < Integer.MAX_VALUE);
                assertTrue(deadline < Long.MAX_VALUE);
                searched.add(target);
                return this;
            }
            @Override public SearchPathTool calc() { throw new AssertionError("expected bounded search"); }
            @Override public boolean isBudgetExceeded() { return target.equals(deferred); }
            @Override public Path getAreaPath() { return null; }
        };
        CalcContext context = new CalcContext();

        executor.calc(context);

        assertEquals(List.of(deferred, exhausted), searched);
        assertNull(context.getResultAction());
        assertNull(context.getTarget());
        assertNull(context.getResultScore());
        assertFalse(executor.unavailableTargetTool.isUnavailable(deferred.getID(), UnavailableType.pfNoAction));
        assertTrue(executor.unavailableTargetTool.isUnavailable(exhausted.getID(), UnavailableType.pfNoAction));

        executor.agentInfo.setTime(11);
        executor.calc(context);
        assertEquals(2, searched.size());
        executor.agentInfo.setTime(12);
        executor.calc(context);
        assertEquals(List.of(deferred, exhausted, deferred), searched);
    }
}
