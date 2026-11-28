package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.precompute.PrecomputeData;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.message.TargetBlockMessage;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.path.Path;
import hfutinvincible.tool.path.SearchPathTool;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import java.util.*;

@HfutTool
@AgentType({PoliceForce.class})
public class TargetBlockTool implements LifeCycle {
    private static final int MAX_SEARCHES_PER_ROUND = 8;
    private static final int MAX_EXPANSIONS = 6_000;
    private static final long SEARCH_BUDGET_NANOS = 30_000_000L;

    private record RouteKey(EntityID from, EntityID to) {}
    private record Responder(EntityID id, Area position) {}

    // Each road keeps only the agents whose latest requests are still relevant.
    private final Map<EntityID, Map<EntityID, Integer>> requestsByArea = new HashMap<>();
    private final Params params = new Params("TargetBlockTool");
    private Set<EntityID> refugeIds = Set.of();
    private int searches;
    private long deadline;

    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired AreaPassableTool areaPassableTool;
    @Autowired MessageManageTool messageTool;
    @Autowired SearchPathTool searchPathTool;
    @Autowired TimeToDeadTool timeToDeadTool;
    @Autowired HumanPositionTool humanPositionTool;

    @Override
    public void preparate() {
        refugeIds = Set.copyOf(worldInfo.getEntityIDsOfType(StandardEntityURN.REFUGE));
    }

    @Override
    public void resume(PrecomputeData precomputeData) {
        preparate();
    }

    @Override
    @After({"MessageManageTool", "AreaPassableTool", "SearchPathTool", "TimeToDeadTool", "HumanPositionTool"})
    public void updateInfo(MessageManager messageManager) {
        int now = agentInfo.getTime();
        searches = 0;
        Integer expiresAt = now + Math.max(1, params.getInt("requestLifetime", 6));
        Map<EntityID, Boolean> blockedAreas = new HashMap<>();
        requestsByArea.entrySet().removeIf(entry -> {
            entry.getValue().values().removeIf(expiry -> expiry <= now);
            return entry.getValue().isEmpty() || !isBlocked(entry.getKey(), blockedAreas);
        });

        Map<RouteKey, List<EntityID>> rescueRoutes = new HashMap<>();
        for (TargetBlockMessage message : messageTool.getReceivedMessages(TargetBlockMessage.class)) {
            if (!(worldInfo.getEntity(message.getFromAreaId()) instanceof Area from)
                    || !(worldInfo.getEntity(message.getToAreaId()) instanceof Area to)) continue;
            if (!(worldInfo.getEntity(message.getAgentId()) instanceof Human requester)
                    || !(requester instanceof AmbulanceTeam || requester instanceof FireBrigade)
                    || requester.isHPDefined() && requester.getHP() <= 0) continue;
            markBlockedAreas(rescueRoute(from, to, rescueRoutes, blockedAreas), message.getAgentId(), expiresAt);
        }

        List<Responder> fireResponders = readyResponders(StandardEntityURN.FIRE_BRIGADE, now,
                params.getInt("minFbLaggingTime", 5));
        List<Responder> ambulanceResponders = readyResponders(StandardEntityURN.AMBULANCE_TEAM, now,
                params.getInt("minAtLaggingTime", 5));
        int ignoreTimeToDead = params.getInt("ignoreTimeToDead", 20);
        Set<EntityID> fireSites = new HashSet<>();
        Set<EntityID> ambulanceSites = new HashSet<>();
        Map<EntityID, List<EntityID>> refugeRoutes = new HashMap<>();
        for (EntityID id : worldInfo.getChanged().getChangedEntities()) {
            if (!(worldInfo.getEntity(id) instanceof Human human) || human.isHPDefined() && human.getHP() <= 0) continue;
            Area site = humanPositionTool.getPositionArea(id);
            if (site == null) continue;

            if (!fireResponders.isEmpty() && human.isBuriednessDefined() && human.getBuriedness() > 0
                    && fireSites.add(site.getID())) {
                markResponderRoute(site, fireResponders, rescueRoutes, blockedAreas, expiresAt);
            }
            if (!ambulanceResponders.isEmpty() && needsAmbulance(human, ignoreTimeToDead)
                    && ambulanceSites.add(site.getID())) {
                markResponderRoute(site, ambulanceResponders, rescueRoutes, blockedAreas, expiresAt);
            }
            if (human instanceof Civilian && human.isDamageDefined() && human.getDamage() == 0 && !refugeIds.isEmpty()) {
                List<EntityID> blockedRoads = refugeRoutes.computeIfAbsent(site.getID(), start ->
                        blockedPartOf(findRefugePath(start), blockedAreas));
                markBlockedAreas(blockedRoads, id, expiresAt);
            }
        }
    }

    private List<Responder> readyResponders(StandardEntityURN type, int now, int maximumAge) {
        List<Responder> ready = new ArrayList<>();
        for (StandardEntity entity : worldInfo.getEntitiesOfType(type)) {
            Human human = (Human) entity;
            int seenAt = humanPositionTool.getUpdateTime(human.getID());
            if (seenAt < 0 || now - seenAt >= maximumAge || seenAt > now) continue;
            if (human.isHPDefined() && human.getHP() <= 0 || human.isBuriednessDefined() && human.getBuriedness() > 0) continue;
            Area position = humanPositionTool.getPositionArea(human.getID());
            if (position != null) ready.add(new Responder(human.getID(), position));
        }
        return ready;
    }

    private boolean needsAmbulance(Human human, int ignoreTimeToDead) {
        if (human instanceof AmbulanceTeam) return false;
        Integer life = timeToDeadTool.getTimeToDeadNowEstimate(human.getID());
        return life != null && life < OptionsTool.KERNEL_TIMESTEPS && life > ignoreTimeToDead;
    }

    private void markResponderRoute(Area site, List<Responder> responders, Map<RouteKey, List<EntityID>> routes,
                                    Map<EntityID, Boolean> blocked, Integer expiresAt) {
        Responder best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (Responder candidate : responders) {
            int distance = worldInfo.getDistance(site, candidate.position());
            if (distance >= 0 && (best == null || distance < bestDistance
                    || distance == bestDistance && candidate.id().getValue() < best.id().getValue())) {
                best = candidate;
                bestDistance = distance;
            }
        }
        if (best != null) markBlockedAreas(rescueRoute(best.position(), site, routes, blocked), best.id(), expiresAt);
    }

    private List<EntityID> rescueRoute(Area from, Area to, Map<RouteKey, List<EntityID>> routes,
                                       Map<EntityID, Boolean> blocked) {
        return routes.computeIfAbsent(new RouteKey(from.getID(), to.getID()), key -> {
            if (!trySearch()) return List.of();
            Path path = searchPathTool.setFromAndTo(from, to).ignoreBlockades()
                    .calc(MAX_EXPANSIONS, deadline).getAreaPath();
            return path == null ? List.of() : blockedPartOf(path.getIDList(), blocked);
        });
    }

    private List<EntityID> blockedPartOf(List<EntityID> path, Map<EntityID, Boolean> blocked) {
        if (path == null) return List.of();
        return path.stream().filter(area -> isBlocked(area, blocked)).toList();
    }

    private boolean isBlocked(EntityID areaId, Map<EntityID, Boolean> blocked) {
        return blocked.computeIfAbsent(areaId, id -> worldInfo.getEntity(id) instanceof Road
                && areaPassableTool.getImpassableRatio(id) > 0);
    }

    private void markBlockedAreas(List<EntityID> blockedAreas, EntityID requester, Integer expiresAt) {
        for (EntityID areaId : blockedAreas) {
            requestsByArea.computeIfAbsent(areaId, ignored -> new HashMap<>()).put(requester, expiresAt);
        }
    }

    public Set<EntityID> getBlockedAreaIds() {
        return Collections.unmodifiableSet(requestsByArea.keySet());
    }

    public Set<EntityID> getBlockedAgentIdsBy(EntityID areaId) {
        Map<EntityID, Integer> requests = requestsByArea.get(areaId);
        return requests == null ? Set.of() : Collections.unmodifiableSet(requests.keySet());
    }

    private boolean trySearch() {
        long now = System.nanoTime();
        if (searches == 0) deadline = now + SEARCH_BUDGET_NANOS;
        if (searches >= MAX_SEARCHES_PER_ROUND || now >= deadline) return false;
        searches++;
        return true;
    }

    // Keep the civilian rule that a road can lead into a refuge, but not into another building.
    private List<EntityID> findRefugePath(EntityID start) {
        if (refugeIds.contains(start)) return List.of(start);
        if (!trySearch()) return null;
        Deque<EntityID> queue = new ArrayDeque<>();
        Map<EntityID, EntityID> parents = new HashMap<>();
        queue.addLast(start);
        parents.put(start, start);
        int remaining = MAX_EXPANSIONS;
        while (!queue.isEmpty() && remaining-- > 0 && System.nanoTime() < deadline) {
            EntityID current = queue.removeFirst();
            if (!(worldInfo.getEntity(current) instanceof Area area)) continue;
            for (EntityID neighbour : area.getNeighbours()) {
                if (parents.containsKey(neighbour)) continue;
                if (refugeIds.contains(neighbour)) {
                    Deque<EntityID> path = new ArrayDeque<>();
                    path.addFirst(neighbour);
                    for (EntityID previous = current; !previous.equals(start); previous = parents.get(previous)) {
                        path.addFirst(previous);
                    }
                    return new ArrayList<>(path);
                }
                if (area instanceof Building || !(worldInfo.getEntity(neighbour) instanceof Building)) {
                    parents.put(neighbour, current);
                    queue.addLast(neighbour);
                }
            }
        }
        return null;
    }
}
