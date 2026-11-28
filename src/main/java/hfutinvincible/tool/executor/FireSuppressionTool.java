package hfutinvincible.tool.executor;

import adf.core.agent.action.common.ActionMove;
import adf.core.agent.action.fire.ActionExtinguish;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.edge.HFUTEdge;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.path.InPartitionSearchPathTool;
import org.apache.log4j.Logger;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.Building;
import rescuecore2.standard.entities.Civilian;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.Refuge;
import rescuecore2.standard.entities.Road;
import rescuecore2.standard.entities.StandardEntity;
import rescuecore2.standard.entities.StandardEntityConstants.Fieryness;
import rescuecore2.worldmodel.EntityID;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

@HfutTool
@AgentType({FireBrigade.class})
public final class FireSuppressionTool implements LifeCycle {
    private static final int THREAT_DISTANCE = 30_000;
    private static final int OCCUPANT_REPORT_LIFETIME = 5;
    private static final int MAX_APPROACH_STEPS = 2;

    private record FireSite(Building building, int occupants, double distance) {}

    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired ScenarioInfo scenarioInfo;
    @Autowired HumanPositionTool positions;
    @Autowired AgentTargetAreaTool claims;
    @Autowired InPartitionSearchPathTool pathCosts;
    @Autowired AreaPassableTool passability;
    @Autowired Logger logger;

    /** Called only after the executor has tried the current rescue tasks. */
    boolean trySuppress(Area here, Set<EntityID> observed, CalcContext context, Consumer<Road> moveTo) {
        if (!Boolean.parseBoolean(System.getProperty("hfut.fire.suppression", "true"))) return false;
        FireBrigade self = (FireBrigade) agentInfo.me();
        if (!canWork(self) || !self.isWaterDefined() || self.getWater() <= 0) return false;

        Config config = scenarioInfo.getRawConfig();
        int maxPower = config.getIntValue("resq-fire.max_extinguish_power_sum",
                config.getIntValue("fire.extinguish.max-sum", 0));
        int range = config.getIntValue("resq-fire.water_distance",
                config.getIntValue("fire.extinguish.max-distance", 0));
        if (maxPower <= 0 || range <= 0) return false;

        double x = agentInfo.getX();
        double y = agentInfo.getY();
        double approachLimit = MAX_APPROACH_STEPS * OptionsTool.MOVING_DISTANCE;
        List<FireBrigade> peers = new ArrayList<>();
        List<FireSite> sites = new ArrayList<>();
        for (EntityID id : observed) {
            StandardEntity entity = worldInfo.getEntity(id);
            if (entity instanceof FireBrigade peer && !self.equals(peer) && canWork(peer)
                    && (!peer.isWaterDefined() || peer.getWater() > 0) && peer.isXDefined() && peer.isYDefined()
                    && claims.getFireRescueClaim(id, agentInfo.getTime()) == null) {
                peers.add(peer);
            } else if (entity instanceof Building building && building.isFierynessDefined()
                    && building.getFierynessEnum() == Fieryness.HEATING) {
                double distance = distance(x, y, building);
                if (distance > range + approachLimit) continue;
                int occupants = threatenedOccupants(building);
                if (occupants > 0) sites.add(new FireSite(building, occupants, distance));
            }
        }
        sites.sort(Comparator.comparing((FireSite site) -> site.distance() > range)
                .thenComparing(Comparator.comparingInt(FireSite::occupants).reversed())
                .thenComparingDouble(FireSite::distance)
                .thenComparingInt(site -> site.building().getID().getValue()));

        for (FireSite site : sites) {
            if (peers.stream().anyMatch(peer -> closerToFire(peer, site, self.getID()))) continue;
            Building fire = site.building();
            if (site.distance() <= range) {
                int power = Math.min(maxPower, self.getWater());
                context.setResultTarget(fire);
                context.setResultAction(new ActionExtinguish(fire, power));
                logger.info("Fire suppression spraying " + fire.getID() + ", water=" + power
                        + ", threatened civilians=" + site.occupants());
                return true;
            }
            Road stand = findStandOffRoad(here, fire, range, approachLimit, x, y);
            if (stand == null) continue;
            // Try at most one approach route with the existing per-turn route budget.
            moveTo.accept(stand);
            if (!(context.getResultAction() instanceof ActionMove move)) return false;
            context.setResultAction(new ActionMove(move.getPath(), stand.getX(), stand.getY()));
            context.setResultTarget(fire);
            logger.info("Fire suppression moving to " + stand.getID() + " for " + fire.getID());
            return true;
        }
        return false;
    }

    private int threatenedOccupants(Building fire) {
        int occupants = 0;
        int now = agentInfo.getTime();
        for (StandardEntity entity : worldInfo.getObjectsInRange(fire, THREAT_DISTANCE)) {
            if (!(entity instanceof Building nearby) || nearby.equals(fire) || nearby instanceof Refuge
                    || nearby.isOnFire() || nearby.isFierynessDefined() && nearby.getFierynessEnum() == Fieryness.BURNT_OUT
                    || distance(fire.getX(), fire.getY(), nearby) > THREAT_DISTANCE) continue;
            for (EntityID id : positions.getHumanIdsOnArea(nearby.getID())) {
                if (!(worldInfo.getEntity(id) instanceof Civilian civilian)
                        || civilian.isHPDefined() && civilian.getHP() <= 0
                        || !nearby.getID().equals(positions.getPosition(id))) continue;
                int reportedAt = positions.getUpdateTime(id);
                if (reportedAt >= 0 && now - reportedAt <= OCCUPANT_REPORT_LIFETIME) occupants++;
            }
        }
        return occupants;
    }

    private Road findStandOffRoad(Area here, Building fire, int range, double approachLimit, double x, double y) {
        Road best = null;
        double bestCost = approachLimit;
        for (StandardEntity entity : worldInfo.getObjectsInRange((int) x, (int) y, (int) approachLimit)) {
            if (!(entity instanceof Road road) || road.equals(here) || !road.isBlockadesDefined()
                    || !road.getBlockades().isEmpty() || distance(road.getX(), road.getY(), fire) > range) continue;
            List<HFUTEdge> edges = passability.getHfutEdgesOf(road.getID());
            if (edges == null) continue;
            for (HFUTEdge edge : edges) {
                Double costToEdge = pathCosts.getCost(edge);
                if (costToEdge == null) continue;
                double edgeX = (edge.getStartX() + (double) edge.getEndX()) / 2;
                double edgeY = (edge.getStartY() + (double) edge.getEndY()) / 2;
                double cost = costToEdge + distance(edgeX, edgeY, road);
                if (cost < bestCost || cost == bestCost
                        && (best == null || road.getID().getValue() < best.getID().getValue())) {
                    best = road;
                    bestCost = cost;
                }
            }
        }
        return best;
    }

    private static boolean closerToFire(FireBrigade peer, FireSite fire, EntityID self) {
        double peerDistance = distance(peer.getX(), peer.getY(), fire.building());
        return peerDistance < fire.distance()
                || peerDistance == fire.distance() && peer.getID().getValue() < self.getValue();
    }

    private static boolean canWork(FireBrigade firefighter) {
        return firefighter.isHPDefined() && firefighter.getHP() > 0
                && firefighter.isBuriednessDefined() && firefighter.getBuriedness() == 0;
    }

    private static double distance(double x, double y, Area target) {
        return Math.hypot(x - target.getX(), y - target.getY());
    }
}
