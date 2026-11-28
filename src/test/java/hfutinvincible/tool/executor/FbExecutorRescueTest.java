package hfutinvincible.tool.executor;

import adf.core.agent.action.fire.ActionRescue;
import adf.core.component.communication.CommunicationMessage;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.message.BaseMessage;
import hfutinvincible.message.FireReinforcementMessage;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.building.RefugeConditionTool;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.human.*;
import hfutinvincible.tool.human.AgentTargetAreaTool.FireRescueClaim;
import hfutinvincible.tool.mediator.FbMediator;
import hfutinvincible.tool.rescue.FireRescueDecisionTool;
import hfutinvincible.tool.targetprovider.FbTargetProvider;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class FbExecutorRescueTest {
    private static final class Scene {
        final StandardWorldModel model = new StandardWorldModel();
        final WorldInfo world = new WorldInfo(model);
        final Building site = new Building(new EntityID(1));
        final FireBrigade firefighter;
        final AgentInfo agent;
        final ChangeSet observed = new ChangeSet();
        final Map<EntityID, Integer> life = new HashMap<>();
        final Map<EntityID, Integer> positionTimes = new HashMap<>();
        final Map<EntityID, FireRescueClaim> rescueReports = new HashMap<>();
        final AgentTargetAreaTool claims = new AgentTargetAreaTool() {
            @Override public FireRescueClaim getFireRescueClaim(EntityID firefighter, int currentTime) {
                return rescueReports.get(firefighter);
            }
            @Override public Set<EntityID> getFirefightersRescuing(EntityID area, EntityID victim, int currentTime) {
                return rescueReports.entrySet().stream()
                        .filter(entry -> entry.getValue().area().equals(area) && entry.getValue().victim().equals(victim))
                        .map(Map.Entry::getKey).collect(Collectors.toSet());
            }
        };
        final FireRescueDecisionTool decision;
        final FbExecutor executor = new FbExecutor();
        final List<FireReinforcementMessage> received = new ArrayList<>();
        final List<FireReinforcementMessage> sent = new ArrayList<>();
        EntityID assignedElsewhere;

        Scene() {
            this(100);
        }

        Scene(int id) {
            firefighter = new FireBrigade(new EntityID(id));
            addArea(site, 0);
            Refuge refuge = new Refuge(new EntityID(2));
            refuge.setBedCapacity(5);
            addArea(refuge, 20000);
            addHuman(firefighter, site, 0);
            agent = new AgentInfo(new PlatoonFire(null, "test", false, false, null, null) {
                @Override public EntityID getID() { return firefighter.getID(); }
            }, model);
            agent.setTime(30);
            world.setChanged(observed);
            HumanPositionTool positions = new HumanPositionTool() {
                @Override public Area getMyPositionArea() { return site; }
                @Override public EntityID getPosition(EntityID id) { return ((Human) model.getEntity(id)).getPosition(); }
                @Override public Area getPositionArea(EntityID id) { return (Area) model.getEntity(getPosition(id)); }
                @Override public int getUpdateTime(EntityID id) { return positionTimes.getOrDefault(id, -1); }
                @Override public Set<EntityID> getHumanIdsOnArea(EntityID area) {
                    return model.getAllEntities().stream().filter(Human.class::isInstance).map(Human.class::cast)
                            .filter(human -> area.equals(human.getPosition()))
                            .map(Human::getID).collect(Collectors.toSet());
                }
            };
            TimeToDeadTool health = new TimeToDeadTool() {
                @Override public Integer getTimeToDeadNowEstimate(EntityID id) { return life.get(id); }
            };
            BuriednessTool burial = new BuriednessTool() {
                @Override public Integer getBuriedness(EntityID id) { return ((Human) model.getEntity(id)).getBuriedness(); }
            };
            decision = new FireRescueDecisionTool(agent, world, positions, health, burial, claims, new RefugeConditionTool());
            executor.agentInfo = agent;
            executor.worldInfo = world;
            executor.humanPositionTool = positions;
            executor.messageTool = new MessageManageTool() {
                @Override public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
                    return received.stream().filter(type::isInstance).map(type::cast).toList();
                }

                @Override public void addMessage(BaseMessage message) {
                    sent.add(assertInstanceOf(FireReinforcementMessage.class, message));
                }
            };
            executor.logger = Logger.getLogger("fire-rescue-test");
            Config config = new Config();
            config.setIntValue("kernel.agents.ignoreuntil", 0);
            executor.scenarioInfo = new ScenarioInfo(config);
            executor.fireSuppressionTool = new FireSuppressionTool();
            executor.fireSuppressionTool.agentInfo = agent;
            executor.targetProvider = new FbTargetProvider() {
                @Override public List<ScoredTarget> getSortedTargets() { return List.of(); }
            };
            executor.fbMediator = new FbMediator() {
                @Override public FireRescueDecisionTool rescueDecision() { return decision; }
                @Override public boolean isAllowed(Area target, FireRescueDecisionTool.Candidate candidate) {
                    return !candidate.id().equals(assignedElsewhere);
                }
            };
        }

        void addArea(Area area, int x) {
            area.setX(x);
            area.setY(0);
            area.setEdges(List.of());
            model.addEntity(area);
        }

        void addHuman(Human human, Area position, int buriedness) {
            human.setPosition(position.getID());
            human.setHP(6000);
            human.setBuriedness(buriedness);
            model.addEntity(human);
            observed.addChange(human, human.getBuriednessProperty());
        }

        Civilian victim(int value, int buriedness, int remainingLife) {
            Civilian civilian = new Civilian(new EntityID(value));
            addHuman(civilian, site, buriedness);
            life.put(civilian.getID(), remainingLife);
            return civilian;
        }

        void claim(FireBrigade responder, int age) {
            AgentTargetAreaRecord record = new AgentTargetAreaRecord();
            record.setTargetAreaId(site.getID());
            record.setLastUpdateTime(agent.getTime() - age);
            claims.recordMap.put(responder.getID(), record);
            positionTimes.put(responder.getID(), agent.getTime() - age);
        }
    }

    @Test void feasibleShortLifeVictimProducesFireActionAndReportsBuilding() {
        Scene scene = new Scene();
        var ambulance = new AmbulanceTeam(new EntityID(101));
        scene.addHuman(ambulance, scene.site, 0);
        scene.positionTimes.put(ambulance.getID(), scene.agent.getTime());
        scene.victim(200, 20, 30);
        Civilian urgent = scene.victim(201, 2, 15);

        CalcContext context = new CalcContext();
        scene.executor.calc(context);

        var action = assertInstanceOf(ActionRescue.class, context.getResultAction());
        assertEquals(urgent.getID(), action.getTarget());
        assertEquals(scene.site, context.getTarget());
    }

    @Test void absentAmbulanceDoesNotRemoveAPatientWhoCanBeDugOut() {
        Scene scene = new Scene();
        Civilian victim = scene.victim(200, 2, 15);
        assertEquals(victim.getID(), scene.decision.bestKnown(scene.site, 0).orElseThrow().id());
    }

    @Test void firefighterTriesAnotherPersonInSameBuildingWhenFirstIsCovered() {
        Scene scene = new Scene();
        Civilian first = scene.victim(200, 1, 30);
        Civilian second = scene.victim(201, 2, 30);
        scene.assignedElsewhere = first.getID();

        CalcContext context = new CalcContext();
        scene.executor.calc(context);

        var action = assertInstanceOf(ActionRescue.class, context.getResultAction());
        assertEquals(second.getID(), action.getTarget());
    }

    @Test void firefighterClaimOnlyAcceleratesDiggingForItsReportedVictim() {
        Scene scene = new Scene();
        Civilian first = scene.victim(200, 10, 11);
        Civilian second = scene.victim(201, 10, 11);
        FireBrigade helper = new FireBrigade(new EntityID(102));
        scene.addHuman(helper, scene.site, 0);
        scene.claim(helper, 1);
        var tentative = scene.decision.bestKnown(scene.site, 0).orElseThrow();
        assertEquals(helper.getID(), tentative.reinforcement(), "an area-only claim can prompt a directed request");
        assertTrue(tentative.peerArrivals().isEmpty(), "an area-only claim confirms neither victim");

        scene.rescueReports.put(helper.getID(), new FireRescueClaim(scene.site.getID(), second.getID(), 29));
        assertEquals(List.of(second.getID()), scene.decision.rank(scene.site, 0, List.of(first, second)).stream()
                .map(FireRescueDecisionTool.Candidate::id).toList());
    }

    @Test void teamCanReachDiggingDeadlineWhenClaimAndArrivalAreCurrent() {
        Scene scene = new Scene();
        Civilian victim = scene.victim(200, 10, 11);
        FireBrigade helper = new FireBrigade(new EntityID(101));
        scene.addHuman(helper, scene.site, 0);
        scene.claim(helper, 6);
        assertTrue(scene.decision.bestKnown(scene.site, 0).isEmpty());
        scene.claim(helper, 1);
        assertEquals(victim.getID(), scene.decision.bestKnown(scene.site, 0).orElseThrow().id());
    }

    @Test void knownPickupRejectsPatientWhenEvenImmediateTransportWouldMissDeadline() {
        Scene scene = new Scene();
        var ambulance = new AmbulanceTeam(new EntityID(101));
        scene.addHuman(ambulance, scene.site, 0);
        scene.positionTimes.put(ambulance.getID(), scene.agent.getTime());
        scene.victim(200, 3, 10);
        assertTrue(scene.decision.bestKnown(scene.site, 0).isEmpty());
        assertFalse(scene.decision.knownBuried(scene.site).isEmpty());
    }

    @Test void twoOnSiteFirefightersCoordinateWhenNeitherCanReachTheDeadlineAlone() {
        Scene lead = new Scene(100);
        Scene helper = new Scene(101);
        Civilian victim = lead.victim(200, 12, 11);
        helper.victim(200, 11, 10);
        FireBrigade nearby = new FireBrigade(helper.firefighter.getID());
        lead.addHuman(nearby, lead.site, 0);
        lead.positionTimes.put(nearby.getID(), 30);
        FireBrigade commander = new FireBrigade(lead.firefighter.getID());
        helper.addHuman(commander, helper.site, 0);
        helper.positionTimes.put(commander.getID(), 30);
        assertTrue(helper.decision.bestKnown(helper.site, 0).isEmpty(), "only the lower ID initiates");

        CalcContext leadAction = new CalcContext();
        lead.executor.calc(leadAction);

        assertEquals(victim.getID(), assertInstanceOf(ActionRescue.class, leadAction.getResultAction()).getTarget());
        FireReinforcementMessage request = lead.sent.get(0);
        assertEquals(nearby.getID(), request.helper());
        assertFalse(request.accepted());
        assertFalse(lead.decision.fireArrivals(lead.site, victim.getID(), true).containsKey(nearby.getID()));

        helper.agent.setTime(31);
        helper.received.add(request);
        CalcContext helperAction = new CalcContext();
        helper.executor.calc(helperAction);

        assertEquals(victim.getID(), assertInstanceOf(ActionRescue.class, helperAction.getResultAction()).getTarget());
        FireReinforcementMessage confirmation = helper.sent.get(0);
        assertTrue(confirmation.accepted());
        lead.agent.setTime(32);
        lead.decision.receiveReinforcements(List.of(confirmation));
        assertEquals(Map.of(nearby.getID(), 0.0),
                lead.decision.fireArrivals(lead.site, victim.getID(), true));

        lead.rescueReports.put(nearby.getID(), new FireRescueClaim(lead.site.getID(), new EntityID(201), 32));
        lead.agent.setTime(33);
        lead.decision.receiveReinforcements(List.of());
        assertTrue(lead.decision.fireArrivals(lead.site, victim.getID(), true).isEmpty(),
                "the later digging report supersedes the earlier acknowledgment");
    }

    @Test void nearbyHelperQualifiesOnlyIfTravelStillAllowsDiggingBeforeTheDeadline() {
        Scene scene = new Scene();
        scene.victim(200, 12, 11);
        FireBrigade teammate = new FireBrigade(new EntityID(101));
        Road road = new Road(new EntityID(3));
        scene.addArea(road, 20000);
        scene.addHuman(teammate, road, 0);
        scene.positionTimes.put(teammate.getID(), scene.agent.getTime());
        assertEquals(teammate.getID(), scene.decision.bestKnown(scene.site, 0).orElseThrow().reinforcement());

        road.setX(900000);
        assertTrue(scene.decision.bestKnown(scene.site, 0).isEmpty());
    }

    @Test void feasibleDeliverySurpassesAPreviousVictimWhoseAmbulanceWillArriveLate() {
        Scene scene = new Scene();
        var ambulance = new AmbulanceTeam(new EntityID(101));
        Road road = new Road(new EntityID(3));
        scene.addArea(road, 360000);
        scene.addHuman(ambulance, road, 0);
        scene.positionTimes.put(ambulance.getID(), scene.agent.getTime());
        Civilian late = scene.victim(200, 1, 15);
        Civilian feasible = scene.victim(201, 1, 50);
        scene.agent.setExecutedAction(-1, new ActionRescue(late.getID()));

        var ranked = scene.decision.rank(scene.site, 0, List.of(late, feasible));

        assertEquals(feasible.getID(), ranked.get(0).id());
        assertEquals(FireRescueDecisionTool.Priority.FEASIBLE, ranked.get(0).priority());
        assertEquals(late.getID(), ranked.get(1).id());
        assertEquals(FireRescueDecisionTool.Priority.LATE, ranked.get(1).priority());
    }

    @Test void newAmbulanceReportReclassifiesAnUnconfirmedRescue() {
        Scene scene = new Scene();
        var ambulance = new AmbulanceTeam(new EntityID(101));
        Road road = new Road(new EntityID(3));
        scene.addArea(road, 360000);
        scene.addHuman(ambulance, road, 0);
        scene.victim(200, 1, 15);

        var unconfirmed = scene.decision.bestKnown(scene.site, 0).orElseThrow();
        assertEquals(FireRescueDecisionTool.Priority.UNCONFIRMED, unconfirmed.priority());
        assertNull(unconfirmed.ambulance());

        scene.agent.setTime(scene.agent.getTime() + 1);
        scene.positionTimes.put(ambulance.getID(), scene.agent.getTime());

        var late = scene.decision.bestKnown(scene.site, 0).orElseThrow();
        assertEquals(FireRescueDecisionTool.Priority.LATE, late.priority());
        assertEquals(ambulance.getID(), late.ambulance());
        assertTrue(late.delivery() > 15);
    }
}
