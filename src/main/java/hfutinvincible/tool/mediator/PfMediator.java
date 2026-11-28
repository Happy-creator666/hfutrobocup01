package hfutinvincible.tool.mediator;

import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.misc.MeasureLengthTool;
import rescuecore2.standard.entities.Area;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;

@HfutTool
@AgentType({PoliceForce.class})
public class PfMediator implements LifeCycle, Mediator<Area> {
    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired AgentTargetAreaTool agentTargetAreaTool;
    @Autowired HumanPositionTool humanPositionTool;
    @Autowired TimeToDeadTool timeToDeadTool;
    @Autowired MeasureLengthTool measureLengthTool;

    private final Params params = new Params("PfMediator");

    @Override
    public boolean isAllowed(@Nonnull Area target) {
        if (!(worldInfo.getEntity(agentInfo.getPosition()) instanceof Area position)) return false;
        EntityID self = agentInfo.getID();
        EntityID targetId = target.getID();
        int now = agentInfo.getTime();
        int ttl = params.getInt("claimTtl", 5);
        int capacity = Math.max(1, params.getInt("tooManyPfSelectHere", 1));
        boolean continuing = hasFreshClaim(self, targetId, now, ttl);
        double distanceToBeat = measureLengthTool.getManhattanLength(position, target);
        if (!continuing) {
            // A newcomer takes over a filled slot only with a clear distance advantage.
            distanceToBeat += params.getDouble("preemptDistanceThreshold", 100000);
        }

        int higherPriority = 0;
        for (EntityID peer : agentTargetAreaTool.getAgentIdsSelectedHere(targetId)) {
            if (self.equals(peer) || !hasFreshClaim(peer, targetId, now, ttl)
                    || !isRecent(humanPositionTool.getUpdateTime(peer), now, ttl)
                    || !(worldInfo.getEntity(peer) instanceof PoliceForce police)
                    || police.isHPDefined() && police.getHP() <= 0
                    || police.isBuriednessDefined() && police.getBuriedness() > 0
                    || Integer.valueOf(0).equals(timeToDeadTool.getLatestTimeToDead(peer))) continue;
            EntityID peerPositionId = humanPositionTool.getPosition(peer);
            if (peerPositionId == null || !(worldInfo.getEntity(peerPositionId) instanceof Area peerPosition)) continue;
            double peerDistance = measureLengthTool.getManhattanLength(peerPosition, target);
            boolean winsTie = !continuing || peer.getValue() < self.getValue();
            if (peerDistance < distanceToBeat || peerDistance == distanceToBeat && winsTie) {
                if (++higherPriority >= capacity) return false;
            }
        }
        return true;
    }

    private boolean hasFreshClaim(EntityID agent, EntityID target, int now, int ttl) {
        return target.equals(agentTargetAreaTool.getTargetAreaId(agent))
                && isRecent(agentTargetAreaTool.getUpdateTime(agent), now, ttl);
    }

    private static boolean isRecent(int time, int now, int ttl) {
        return time >= 0 && time <= now && now - time <= ttl;
    }
}
