package hfutinvincible.tool.executor;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.SearchPathTool;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardWorldModel;
import rescuecore2.worldmodel.EntityID;

import java.util.List;
import java.util.Set;

import static hfutinvincible.tool.executor.FireRoutePlanner.Status.DEFERRED;
import static hfutinvincible.tool.executor.FireRoutePlanner.Status.FOUND;
import static hfutinvincible.tool.executor.FireRoutePlanner.Status.UNREACHABLE;
import static org.junit.jupiter.api.Assertions.*;

class FireRoutePlannerTest {
    private static final class StubSearch extends SearchPathTool {
        private int calls;
        private int expansions;
        private long deadline;
        private boolean exceeded;

        @Override public SearchPathTool setFromAndTo(Area from, Area target) { return this; }
        @Override public SearchPathTool calc(int maxExpansions, long deadlineNanos) {
            calls++;
            expansions = maxExpansions;
            deadline = deadlineNanos;
            return this;
        }
        @Override public SearchPathTool calc() { throw new AssertionError("expected a bounded route search"); }
        @Override public boolean isBudgetExceeded() { return exceeded; }
        @Override public Path getAreaPath() { return null; }
    }

    private static final class Scene {
        final Params params = new Params("FbExecutor");
        final AgentInfo agentInfo = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null),
                new StandardWorldModel()) {
            @Override public long getThinkTimeMillis() { return thinkMillis; }
        };
        final AreaPassableTool passability = new AreaPassableTool() {
            @Override public long getRevision() { return revision; }
        };
        final StubSearch search = new StubSearch();
        final ScenarioInfo scenario;
        final FireRoutePlanner planner;
        final Road start = new Road(new EntityID(1));
        final Road middle = new Road(new EntityID(2));
        final Building target = new Building(new EntityID(3));
        long now;
        long thinkMillis;
        long revision;

        Scene() {
            Config config = new Config();
            config.setIntValue("kernel.agents.think-time", 1000);
            scenario = new ScenarioInfo(config);
            agentInfo.setTime(20);
            planner = new FireRoutePlanner(agentInfo, scenario, passability, search, () -> now);
        }

        void advance(int rounds) { agentInfo.setTime(agentInfo.getTime() + rounds); }
    }

    @Test void countAndExpansionCapsApplyPerRound() {
        Scene s = new Scene();
        int limit = s.params.getInt("maxRouteSearchesPerCycle", 6);
        for (int i = 0; i < limit; i++) {
            assertEquals(UNREACHABLE, s.planner.plan(s.start, new Building(new EntityID(100 + i))).status());
        }
        assertEquals(s.params.getInt("maxRouteExpansions", 6000), s.search.expansions);
        assertFalse(s.planner.canTry(s.start, s.target));
        assertEquals(DEFERRED, s.planner.plan(s.start, s.target).status());
        assertEquals(limit, s.search.calls);
        s.advance(1);
        assertTrue(s.planner.canTry(s.start, s.target));
        assertEquals(UNREACHABLE, s.planner.plan(s.start, s.target).status());
        assertEquals(limit + 1, s.search.calls);
    }

    @Test void deadlineRespectsTimeRemainingInTheAgentTurn() {
        Scene s = new Scene();
        s.thinkMillis = 994;
        assertEquals(UNREACHABLE, s.planner.plan(s.start, s.target).status());
        assertEquals(1_000_000L, s.search.deadline);
        s.now = s.search.deadline;
        assertEquals(DEFERRED, s.planner.plan(s.start, s.target).status());
        assertEquals(1, s.search.calls);
    }

    @Test void keptRouteCanUseTheRemainingSuffixUntilItExpiresOrRoadStatusChanges() {
        Scene s = new Scene();
        FireRoutePlanner.Route first = new FireRoutePlanner.Route(FOUND,
                List.of(s.start.getID(), s.middle.getID(), s.target.getID()), s.agentInfo.getTime(), s.revision);
        s.planner.retain(first);
        s.advance(1);
        FireRoutePlanner.Route suffix = s.planner.plan(s.middle, s.target);
        assertEquals(FOUND, suffix.status());
        assertEquals(List.of(s.middle.getID(), s.target.getID()), suffix.path());
        assertEquals(first.searchedAt(), suffix.searchedAt());
        assertEquals(0, s.search.calls);

        s.planner.retain(suffix);
        s.advance(s.params.getInt("routeReuseSteps", 3));
        assertEquals(UNREACHABLE, s.planner.plan(s.middle, s.target).status());
        assertEquals(1, s.search.calls);

        s.planner.retain(new FireRoutePlanner.Route(FOUND, suffix.path(), s.agentInfo.getTime(), s.revision));
        s.revision++;
        assertEquals(UNREACHABLE, s.planner.plan(s.middle, s.target).status());
        assertEquals(2, s.search.calls);
    }

    @Test void searchTimeoutNeverSendsATargetToTheBlockCooldown() {
        Scene s = new Scene();
        FbExecutor executor = new FbExecutor();
        executor.agentInfo = s.agentInfo;
        executor.scenarioInfo = s.scenario;
        executor.areaPassableTool = s.passability;
        executor.searchPathTool = s.search;
        executor.unavailableTargetTool = new UnavailableTargetTool();
        executor.logger = Logger.getLogger("fire-route-test");
        CalcContext context = new CalcContext();

        s.search.exceeded = true;
        executor.getAction(s.start, s.target, context, Set.of());
        assertEquals(1, s.search.calls);
        assertNull(context.getResultAction());
        assertFalse(executor.unavailableTargetTool.isUnavailable(s.target.getID(), UnavailableType.block));

        s.advance(1);
        s.search.exceeded = false;
        executor.getAction(s.start, s.target, context, Set.of());
        assertEquals(1, s.search.calls);
        s.advance(1);
        executor.getAction(s.start, s.target, context, Set.of());
        assertEquals(2, s.search.calls);
        assertTrue(executor.unavailableTargetTool.isUnavailable(s.target.getID(), UnavailableType.block));
    }
}
