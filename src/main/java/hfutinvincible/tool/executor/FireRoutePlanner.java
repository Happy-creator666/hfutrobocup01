package hfutinvincible.tool.executor;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.SearchPathTool;
import rescuecore2.standard.entities.Area;
import rescuecore2.worldmodel.EntityID;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

final class FireRoutePlanner {
    enum Status { FOUND, UNREACHABLE, DEFERRED }

    record Route(Status status, List<EntityID> path, int searchedAt, long revision) {
        private static Route withoutPath(Status status) {
            return new Route(status, List.of(), -1, -1);
        }
    }

    private final AgentInfo agentInfo;
    private final ScenarioInfo scenarioInfo;
    private final AreaPassableTool passability;
    private final SearchPathTool search;
    private final LongSupplier nanoTime;
    private final Params params = new Params("FbExecutor");
    private final Map<EntityID, Integer> retryAt = new HashMap<>();
    private int cycle = Integer.MIN_VALUE;
    private int searches;
    private long deadline;
    private Route retained;

    FireRoutePlanner(AgentInfo agentInfo, ScenarioInfo scenarioInfo, AreaPassableTool passability,
                     SearchPathTool search, LongSupplier nanoTime) {
        this.agentInfo = agentInfo;
        this.scenarioInfo = scenarioInfo;
        this.passability = passability;
        this.search = search;
        this.nanoTime = nanoTime;
    }

    boolean canTry(Area from, Area target) {
        startCycle();
        return reusableIndex(from, target) >= 0 || maySearch(target.getID());
    }

    Route plan(Area from, Area target) {
        startCycle();
        int index = reusableIndex(from, target);
        if (index >= 0) {
            return new Route(Status.FOUND, List.copyOf(retained.path().subList(index, retained.path().size())),
                    retained.searchedAt(), retained.revision());
        }
        if (!maySearch(target.getID())) return Route.withoutPath(Status.DEFERRED);

        searches++;
        Path path = search.setFromAndTo(from, target).calc(setting("maxRouteExpansions", 6000), deadline).getAreaPath();
        if (search.isBudgetExceeded()) {
            // Give other candidates a chance on the following turn.
            retryAt.put(target.getID(), cycle + 2);
            return Route.withoutPath(Status.DEFERRED);
        }
        if (path == null) return Route.withoutPath(Status.UNREACHABLE);
        List<EntityID> ids = path.getIDList();
        if (ids.size() < 2 || !ids.get(0).equals(from.getID()) || !ids.get(ids.size() - 1).equals(target.getID())) {
            return Route.withoutPath(Status.UNREACHABLE);
        }
        return new Route(Status.FOUND, List.copyOf(ids), cycle, passability.getRevision());
    }

    void retain(Route route) {
        retained = route;
    }

    void keepOnlySelectedPath(List<EntityID> selectedPath) {
        if (retained != null && !retained.path().equals(selectedPath)) retained = null;
    }

    private int reusableIndex(Area from, Area target) {
        if (retained == null || retained.revision() != passability.getRevision()
                || cycle - retained.searchedAt() > setting("routeReuseSteps", 3)) return -1;
        List<EntityID> path = retained.path();
        if (!target.getID().equals(path.get(path.size() - 1))) return -1;
        // The final entry has no remaining segment to follow.
        return path.subList(0, path.size() - 1).lastIndexOf(from.getID());
    }

    private boolean maySearch(EntityID target) {
        return searches < setting("maxRouteSearchesPerCycle", 6) && nanoTime.getAsLong() < deadline
                && !retryAt.containsKey(target);
    }

    private void startCycle() {
        if (cycle == agentInfo.getTime()) return;
        cycle = agentInfo.getTime();
        searches = 0;
        retryAt.values().removeIf(time -> time <= cycle);
        int thinkLimit = scenarioInfo.getRawConfig().getIntValue("kernel.agents.think-time", 1000);
        long remaining = Math.max(0, thinkLimit - agentInfo.getThinkTimeMillis() - 5);
        long milliseconds = Math.min(setting("routePlanningMillis", 60), remaining);
        deadline = nanoTime.getAsLong() + milliseconds * 1_000_000L;
    }

    private int setting(String key, int fallback) {
        return Math.max(1, params.getInt(key, fallback));
    }
}
