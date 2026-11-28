package hfutinvincible.tool.rescue;

import adf.core.agent.action.fire.ActionRescue;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.message.FireReinforcementMessage;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.building.RefugeConditionTool;
import hfutinvincible.tool.human.AgentTargetAreaRecord;
import hfutinvincible.tool.human.AgentTargetAreaTool;
import hfutinvincible.tool.human.BuriednessTool;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.misc.OptionsTool;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nullable;
import java.util.*;

/** Firefighter planning in simulation rounds, using this agent's observations and received messages. */
public final class FireRescueDecisionTool {
    private static final int REINFORCEMENT_TRAVEL_LIMIT = 3;
    private static final int REINFORCEMENT_MESSAGE_LIFETIME = 3;

    public enum Priority { FEASIBLE, UNCONFIRMED, LATE }

    public record Candidate(EntityID id, int buriedness, double latestDigCompletion, double score,
                            Map<EntityID, Double> peerArrivals, @Nullable EntityID reinforcement,
                            double release, double delivery, @Nullable EntityID ambulance, Priority priority) {}
    private record Ambulance(EntityID id, Area position, @Nullable EntityID target) {}
    private record Pickup(EntityID ambulance, double arrival) {}
    private record Reinforcement(EntityID helper, double release) {}

    private final AgentInfo agentInfo;
    private final WorldInfo worldInfo;
    private final HumanPositionTool positions;
    private final TimeToDeadTool health;
    private final BuriednessTool burial;
    private final AgentTargetAreaTool claims;
    private final RefugeConditionTool refuges;
    private final Params params = new Params("FireRescueDecisionTool");
    private final Params ambulanceParams = new Params("AmbulanceDecisionTool");
    private final Params crewParams = new Params("FbMediator");

    private int updateCycle = Integer.MIN_VALUE;
    private List<Ambulance> availableAmbulances = List.of();
    private final Map<EntityID, Double> transportCosts = new HashMap<>();
    private FireReinforcementMessage pendingRequest;
    private int requestStarted;
    private int confirmedAt = -1;
    private EntityID failedRequestVictim;
    private int retryAt;
    private FireReinforcementMessage incomingRequest;
    private int heardAt;

    public FireRescueDecisionTool(AgentInfo agentInfo, WorldInfo worldInfo, HumanPositionTool positions,
            TimeToDeadTool health, BuriednessTool burial, AgentTargetAreaTool claims, RefugeConditionTool refuges) {
        this.agentInfo = agentInfo;
        this.worldInfo = worldInfo;
        this.positions = positions;
        this.health = health;
        this.burial = burial;
        this.claims = claims;
        this.refuges = refuges;
    }

    public List<Human> knownBuried(Area target) {
        return positions.getHumanIdsOnArea(target.getID()).stream()
                .map(worldInfo::getEntity)
                .filter(Human.class::isInstance)
                .map(Human.class::cast)
                .filter(human -> !human.getID().equals(agentInfo.getID()))
                .filter(human -> target.getID().equals(positions.getPosition(human.getID())))
                .filter(human -> !human.isHPDefined() || human.getHP() > 0)
                .filter(human -> buriedness(human) > 0)
                .toList();
    }

    public Optional<Candidate> bestKnown(Area target, double arrival) {
        return rank(target, arrival, knownBuried(target)).stream().findFirst();
    }

    public List<Candidate> rank(Area target, double arrival, Collection<? extends Human> knownBuried) {
        return rank(target, arrival, knownBuried, null);
    }

    public List<Candidate> rank(Area target, double arrival, Collection<? extends Human> knownBuried,
                                @Nullable EntityID excludedAmbulance) {
        if (knownBuried.isEmpty() || !Double.isFinite(arrival) || arrival < 0) return List.of();
        double matchRemaining = OptionsTool.KERNEL_TIMESTEPS - agentInfo.getTime();
        double safety = ambulanceParams.getDouble("safetySteps", 3);
        boolean onlyKnownVictim = knownBuried.size() == 1 && knownBuried(target).size() == 1;
        int crewLimit = Math.max(1, crewParams.getInt("tooManyFbSelectHere", 10));
        boolean hasCivilian = knownBuried.stream().anyMatch(Civilian.class::isInstance);
        Pickup pickup = hasCivilian ? bestPickup(target, excludedAmbulance) : null;
        double transport = hasCivilian ? transportCost(target) : Double.POSITIVE_INFINITY;
        List<Candidate> candidates = new ArrayList<>();
        for (Human human : knownBuried) {
            Map<EntityID, Double> peerArrivals = Map.copyOf(fireArrivals(target, human.getID(), onlyKnownVictim));
            List<Double> arrivals = new ArrayList<>(peerArrivals.values());
            arrivals.add(arrival);
            int work = buriedness(human);
            if (work <= 0) continue;
            Integer lifeEstimate = health.getTimeToDeadNowEstimate(human.getID());
            boolean knownLife = lifeEstimate != null && lifeEstimate != OptionsTool.KERNEL_TIMESTEPS;
            double life = knownLife ? lifeEstimate : matchRemaining;
            double deadline = Math.min(knownLife ? life - safety : life, matchRemaining);
            boolean civilian = human instanceof Civilian;
            boolean pickupKnown = civilian && pickup != null && Double.isFinite(transport);
            double digBy = pickupKnown ? deadline - transport - 2 : deadline;
            double release = diggingCompletion(work, arrivals, crewLimit);
            EntityID reinforcement = null;
            if (release > digBy) {
                // Faster excavation cannot make a late ambulance reach the deadline.
                if (pickupKnown && pickup.arrival() > digBy) continue;
                Reinforcement plan = findReinforcement(target, human.getID(), arrival, work, digBy, arrivals,
                        peerArrivals.keySet(), crewLimit);
                if (plan == null) continue;
                reinforcement = plan.helper();
                release = plan.release();
            }
            double score;
            double delivery;
            EntityID ambulance = null;
            Priority priority;
            if (!civilian) {
                score = release / (1 + 4 / (1 + deadline - release));
                delivery = release;
                priority = Priority.FEASIBLE;
            } else if (!pickupKnown) {
                double estimatedDelivery = Double.isFinite(transport) ? transport + 2 : 0;
                score = release + estimatedDelivery + params.getDouble("unconfirmedPickupPenalty", 8);
                delivery = Double.POSITIVE_INFINITY;
                priority = Priority.UNCONFIRMED;
            } else {
                var estimate = RescuePolicy.evaluate(life, pickup.arrival(), release, transport, 0,
                        knownLife ? safety : 0, matchRemaining, knownLife ? 1 : 0.5);
                delivery = estimate.completion();
                ambulance = pickup.ambulance();
                priority = estimate.feasible() ? Priority.FEASIBLE : Priority.LATE;
                score = estimate.feasible() ? estimate.score() : release + Math.max(0, delivery - deadline);
            }
            candidates.add(new Candidate(human.getID(), work, digBy, score, peerArrivals, reinforcement,
                    release, delivery, ambulance, priority));
        }
        EntityID previousVictim = agentInfo.getExecutedAction(-1) instanceof ActionRescue rescue ? rescue.getTarget() : null;
        candidates.sort(Comparator.comparing(Candidate::priority)
                .thenComparing(candidate -> !candidate.id().equals(previousVictim))
                .thenComparingDouble(Candidate::score).thenComparingInt(candidate -> candidate.id().getValue()));
        return candidates;
    }

    private static double diggingCompletion(int work, List<Double> arrivals, int limit) {
        return RescuePolicy.diggingCompletion(work, arrivals.stream().sorted().limit(limit).toList());
    }

    @Nullable
    private Reinforcement findReinforcement(Area site, EntityID victim, double myArrival, int work, double digBy,
                                             List<Double> arrivals, Set<EntityID> assigned, int crewLimit) {
        int now = agentInfo.getTime();
        if (crewLimit <= 1 || digBy <= myArrival
                || victim.equals(failedRequestVictim) && now < retryAt) return null;
        EntityID self = agentInfo.getID();
        List<Double> reinforced = new ArrayList<>(arrivals);
        reinforced.add(0.0);
        Reinforcement best = null;
        for (StandardEntity entity : worldInfo.getEntitiesOfType(StandardEntityURN.FIRE_BRIGADE)) {
            FireBrigade firefighter = (FireBrigade) entity;
            EntityID worker = firefighter.getID();
            if (worker.equals(self) || assigned.contains(worker) || !canWork(firefighter)) continue;
            boolean stillAsking = pendingRequest != null && pendingRequest.victim().equals(victim)
                    && pendingRequest.area().equals(site.getID()) && pendingRequest.helper().equals(worker);
            if (claims.getFireRescueClaim(worker, now) != null) continue;
            Area position = recentPosition(worker);
            if (position == null) continue;
            double travel = arrival(position, site);
            if (travel > REINFORCEMENT_TRAVEL_LIMIT) continue;
            // For coworkers already at the scene, the lower ID sends the request.
            if (myArrival == 0 && travel == 0 && worker.getValue() < self.getValue() && !stillAsking) continue;
            AgentTargetAreaRecord current = claims.recordMap.get(worker);
            if (!stillAsking && current != null && current.getTargetAreaId() != null
                    && recent(current.getLastUpdateTime(), "claimTtl", 5)
                    && worldInfo.getEntity(current.getTargetAreaId()) instanceof Area target
                    && !target.equals(site) && !knownBuried(target).isEmpty()) continue;
            reinforced.set(reinforced.size() - 1, myArrival + 1 + travel);
            double release = diggingCompletion(work, reinforced, crewLimit);
            if (release > digBy) continue;
            if (stillAsking) return new Reinforcement(worker, release);
            if (best == null || release < best.release()
                    || release == best.release() && worker.getValue() < best.helper().getValue()) {
                best = new Reinforcement(worker, release);
            }
        }
        return best;
    }

    public void receiveReinforcements(List<FireReinforcementMessage> messages) {
        int now = agentInfo.getTime();
        EntityID self = agentInfo.getID();
        if (incomingRequest != null && now - heardAt >= REINFORCEMENT_MESSAGE_LIFETIME) incomingRequest = null;
        for (FireReinforcementMessage message : messages) {
            if (message.digBy() <= now) continue;
            if (message.accepted() && pendingRequest != null && pendingRequest.matches(message)) {
                confirmedAt = now;
            } else if (!message.accepted() && self.equals(message.helper())
                    && worldInfo.getEntity(message.requester()) instanceof FireBrigade leader && canWork(leader)
                    && (incomingRequest == null || incomingRequest.matches(message)
                        || message.digBy() < incomingRequest.digBy()
                        || message.digBy() == incomingRequest.digBy()
                            && message.requester().getValue() < incomingRequest.requester().getValue())) {
                incomingRequest = message;
                heardAt = now;
            }
        }
        if (pendingRequest == null) return;
        var rescue = claims.getFireRescueClaim(pendingRequest.helper(), now);
        if (rescue != null) {
            if (rescue.area().equals(pendingRequest.area()) && rescue.victim().equals(pendingRequest.victim())) {
                confirmedAt = Math.max(confirmedAt, rescue.reportedAt());
            } else if (rescue.reportedAt() >= Math.max(requestStarted, confirmedAt - 1)) {
                pendingRequest = null;
                return;
            }
        }
        if (now - Math.max(requestStarted, confirmedAt) >= REINFORCEMENT_MESSAGE_LIFETIME) {
            failedRequestVictim = pendingRequest.victim();
            retryAt = now + REINFORCEMENT_MESSAGE_LIFETIME;
            pendingRequest = null;
        }
    }

    @Nullable
    public FireReinforcementMessage requestReinforcement(Area site, Candidate candidate) {
        int now = agentInfo.getTime();
        EntityID helper = candidate.reinforcement();
        if (pendingRequest != null && site.getID().equals(pendingRequest.area())
                && candidate.id().equals(pendingRequest.victim()) && helper == null
                && confirmedAt >= 0 && now - confirmedAt < REINFORCEMENT_MESSAGE_LIFETIME) {
            helper = pendingRequest.helper();
        }
        if (helper == null) {
            pendingRequest = null;
            return null;
        }
        int digBy = now + (int) Math.floor(candidate.latestDigCompletion());
        var request = new FireReinforcementMessage(agentInfo.getID(), helper, site.getID(), candidate.id(),
                candidate.buriedness(), digBy, false);
        if (pendingRequest == null || !pendingRequest.matches(request)) {
            requestStarted = now;
            confirmedAt = -1;
        }
        pendingRequest = request;
        return request;
    }

    @Nullable
    public FireReinforcementMessage helpRequest(Area here) {
        if (incomingRequest == null || !(worldInfo.getEntity(incomingRequest.area()) instanceof Area site)) return null;
        int now = agentInfo.getTime();
        double travel = arrival(here, site);
        if (travel > REINFORCEMENT_TRAVEL_LIMIT || incomingRequest.digBy() <= now) return null;
        if (agentInfo.getExecutedAction(-1) instanceof ActionRescue previous
                && !previous.getTarget().equals(incomingRequest.victim())
                && knownBuried(here).stream().anyMatch(human -> human.getID().equals(previous.getTarget()))) return null;
        Human observed = worldInfo.getEntity(incomingRequest.victim()) instanceof Human human ? human : null;
        if (observed != null && ((observed.isHPDefined() && observed.getHP() <= 0)
                || buriedness(observed) == 0)) return null;
        int work = Math.max(1, incomingRequest.work() - (now - heardAt + 1));
        if (observed != null && burial.getUpdateTime(observed.getID()) >= heardAt - 1 && buriedness(observed) > 0) {
            work = buriedness(observed);
        }
        double release = RescuePolicy.diggingCompletion(work, List.of(0.0, travel));
        return now + release <= incomingRequest.digBy() ? incomingRequest : null;
    }

    public Map<EntityID, Double> fireArrivals(Area target, @Nullable EntityID victim, boolean allowAreaOnly) {
        Map<EntityID, Double> arrivals = new HashMap<>();
        int time = agentInfo.getTime();
        EntityID pendingHelper = null;
        if (pendingRequest != null && pendingRequest.area().equals(target.getID())
                && pendingRequest.victim().equals(victim)) {
            pendingHelper = pendingRequest.helper();
            if (confirmedAt >= 0 && time - confirmedAt < REINFORCEMENT_MESSAGE_LIFETIME
                    && worldInfo.getEntity(pendingHelper) instanceof FireBrigade fb && canWork(fb)) {
                Area position = positions.getPositionArea(pendingHelper);
                if (position != null) arrivals.put(pendingHelper, arrival(position, target));
            }
        }
        if (victim != null) {
            for (EntityID id : claims.getFirefightersRescuing(target.getID(), victim, time)) {
                if (id.equals(agentInfo.getID()) || !(worldInfo.getEntity(id) instanceof FireBrigade fb)
                        || !canWork(fb)) continue;
                Area position = recentPosition(id);
                if (position == null || position.equals(target)) arrivals.put(id, 0.0);
            }
        }
        if (!allowAreaOnly) return arrivals;
        for (var entry : claims.recordMap.entrySet()) {
            EntityID id = entry.getKey();
            AgentTargetAreaRecord claim = entry.getValue();
            if (id.equals(agentInfo.getID()) || !target.getID().equals(claim.getTargetAreaId())
                    || !recent(claim.getLastUpdateTime(), "claimTtl", 5)) continue;
            if (id.equals(pendingHelper)) continue;
            if (victim != null && claims.getFireRescueClaim(id, time) != null) continue;
            if (!(worldInfo.getEntity(id) instanceof FireBrigade firefighter) || !canWork(firefighter)) continue;
            Area current = recentPosition(id);
            if (current != null) arrivals.put(id, arrival(current, target));
        }
        return arrivals;
    }

    public double myArrival(Area target) {
        return arrival(positions.getMyPositionArea(), target);
    }

    public double arrival(Area from, Area to) {
        if (from.equals(to)) return 0;
        double distance = Math.hypot((double) from.getX() - to.getX(), (double) from.getY() - to.getY());
        return Math.max(1, Math.ceil(distance / Math.max(1, OptionsTool.MOVING_DISTANCE)
                * ambulanceParams.getDouble("travelTimeFactor", 1.3)));
    }

    private int buriedness(Human human) {
        Integer estimate = burial.getBuriedness(human.getID());
        return estimate == null ? (human.isBuriednessDefined() ? human.getBuriedness() : -1) : estimate;
    }

    private boolean canWork(Human responder) {
        return (!responder.isHPDefined() || responder.getHP() > 0) && buriedness(responder) == 0;
    }

    private boolean recent(int timestamp, String key, int defaultTtl) {
        int age = agentInfo.getTime() - timestamp;
        return timestamp >= 0 && age >= 0 && age <= ambulanceParams.getInt(key, defaultTtl);
    }

    private Area recentPosition(EntityID id) {
        if (!recent(positions.getUpdateTime(id), "claimTtl", 5)) return null;
        return positions.getPositionArea(id);
    }

    @Nullable
    private Pickup bestPickup(Area target, @Nullable EntityID excludedAmbulance) {
        refreshAmbulances();
        Pickup best = null;
        for (Ambulance responder : availableAmbulances) {
            if (responder.id().equals(excludedAmbulance)
                    || responder.target() != null && !target.getID().equals(responder.target())) continue;
            double travel = arrival(responder.position(), target);
            if (best == null || travel < best.arrival()
                    || travel == best.arrival() && responder.id().getValue() < best.ambulance().getValue()) {
                best = new Pickup(responder.id(), travel);
            }
        }
        return best;
    }

    private void refreshAmbulances() {
        if (updateCycle == agentInfo.getTime()) return;
        updateCycle = agentInfo.getTime();
        transportCosts.clear();
        Set<EntityID> loaded = new HashSet<>();
        for (StandardEntity entity : worldInfo.getEntitiesOfType(StandardEntityURN.CIVILIAN)) {
            EntityID position = positions.getPosition(entity.getID());
            if (position != null && worldInfo.getEntity(position) instanceof AmbulanceTeam) loaded.add(position);
        }
        List<Ambulance> available = new ArrayList<>();
        for (StandardEntity entity : worldInfo.getEntitiesOfType(StandardEntityURN.AMBULANCE_TEAM)) {
            EntityID id = entity.getID();
            if (loaded.contains(id) || !canWork((Human) entity)) continue;
            Area current = recentPosition(id);
            if (current == null) continue;
            AgentTargetAreaRecord claim = claims.recordMap.get(id);
            EntityID target = claim != null && recent(claim.getLastUpdateTime(), "claimTtl", 5)
                    ? claim.getTargetAreaId() : null;
            available.add(new Ambulance(id, current, target));
        }
        availableAmbulances = available;
    }

    private double transportCost(Area target) {
        return transportCosts.computeIfAbsent(target.getID(), id -> {
            double best = Double.POSITIVE_INFINITY;
            for (StandardEntity entity : worldInfo.getEntitiesOfType(StandardEntityURN.REFUGE)) {
                Refuge refuge = (Refuge) entity;
                if (refuge.isBedCapacityDefined() && refuge.getBedCapacity() <= 0) continue;
                var record = refuges.recordMap.get(refuge.getID());
                boolean fresh = refuge.isBedCapacityDefined() && record != null
                        && recent(record.getLastUpdateTime(), "informationTtl", 10);
                double cost = RescuePolicy.refugeCost(arrival(target, refuge),
                        fresh ? refuges.getFreeBedsNum(refuge.getID()) : null,
                        fresh ? refuges.getWaitingListNum(refuge.getID()) : null, fresh,
                        ambulanceParams.getDouble("queueStepsPerPerson", 3),
                        ambulanceParams.getDouble("unknownRefugePenalty", 4),
                        ambulanceParams.getDouble("fullRefugePenalty", 15));
                best = Math.min(best, cost);
            }
            return best;
        });
    }
}
