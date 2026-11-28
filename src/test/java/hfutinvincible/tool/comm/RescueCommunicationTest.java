package hfutinvincible.tool.comm;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.communication.standard.StandardCommunicationModule;
import adf.core.agent.communication.standard.bundle.StandardMessageBundle;
import adf.core.agent.communication.standard.bundle.information.MessageFireBrigade;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.platoon.PlatoonFire;
import hfutinvincible.message.FireReinforcementMessage;
import hfutinvincible.message.TargetBlockMessage;
import hfutinvincible.mock.HFUTChannelSubscriber;
import hfutinvincible.mock.HFUTMessageCoordinator;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.UnavailableType;
import hfutinvincible.tool.human.HumanPositionTool;
import hfutinvincible.tool.human.TimeToDeadTool;
import hfutinvincible.tool.partition.Partition;
import hfutinvincible.tool.partition.SinglePartition;
import hfutinvincible.tool.partition.StaticPartitionTool;
import org.apache.log4j.Logger;
import org.junit.jupiter.api.Test;
import rescuecore2.config.Config;
import rescuecore2.messages.Command;
import rescuecore2.messages.Message;
import rescuecore2.standard.entities.*;
import rescuecore2.standard.messages.AKSpeak;
import rescuecore2.worldmodel.EntityID;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RescueCommunicationTest {
    @Test void firstEligibleBlockedTargetUsesTheOnlyRadioSlot() throws ReflectiveOperationException {
        var model = new StandardWorldModel();
        var firefighter = new FireBrigade(new EntityID(1));
        model.addEntity(firefighter);
        EntityID from = new EntityID(10);
        EntityID oldReport = new EntityID(20);
        EntityID recentReport = new EntityID(21);
        var agent = new RadioAgent(firefighter.getID(), model, scenario());
        MessageManageTool tool = toolFor(agent);
        set(tool, "humanPositionTool", new HumanPositionTool() {
            @Override public EntityID getPosition(EntityID id) { return from; }
        });
        set(tool, "timeToDeadTool", new TimeToDeadTool());
        set(tool, "staticPartitionTool", new StaticPartitionTool() {
            @Override public Partition<EntityID> getAssignedPartition() {
                return new SinglePartition<>(0, Set.of(recentReport), recentReport);
            }
        });
        set(tool, "unavailableTargetTool", new UnavailableTargetTool() {
            @Override public java.util.stream.Stream<EntityID> getAllUnavailableTargets(UnavailableType... types) {
                return java.util.stream.Stream.of(oldReport, recentReport);
            }
            @Override public boolean isUnavailableTargetISee(EntityID id) { return id.equals(recentReport); }
        });

        tool.sendTargetBlockMessageByRadioAndVoice();

        @SuppressWarnings("unchecked")
        var radio = (List<TargetBlockMessage>) field("messagesToSendByRadio").get(tool);
        assertEquals(1, radio.size());
        assertEquals(recentReport, radio.get(0).getToAreaId());
    }

    @Test void oneRescueReportReachesAmbulanceThroughSharedLowBandwidthChannel() throws ReflectiveOperationException {
        var model = new StandardWorldModel();
        var fire = new FireBrigade(new EntityID(1));
        var ambulance = new AmbulanceTeam(new EntityID(2));
        model.addEntity(fire);
        model.addEntity(ambulance);
        model.addEntity(new PoliceForce(new EntityID(3)));
        fire.setPosition(new EntityID(10));
        fire.setHP(5000);
        fire.setDamage(20);
        fire.setBuriedness(0);
        fire.setWater(5000);
        var scenario = scenario(32, 40);
        var sender = new RadioAgent(fire.getID(), model, scenario);
        var receiver = new RadioAgent(ambulance.getID(), model, scenario);
        var sendManager = subscribed(sender);
        var receiveManager = subscribed(receiver);
        assertArrayEquals(new int[]{2}, sendManager.getChannels());
        assertArrayEquals(sendManager.getChannels(), receiveManager.getChannels());

        var victim = new EntityID(100);
        var report = new MessageFireBrigade(true, fire, MessageFireBrigade.ACTION_RESCUE, victim);
        sendManager.addMessage(new MessageFireBrigade(true, fire, MessageFireBrigade.ACTION_MOVE, fire.getPosition()));
        sendManager.addMessage(report);
        sendManager.addMessage(report);
        sendManager.coordinateMessages(sender.agentInfo, sender.worldInfo, scenario);
        var module = new StandardCommunicationModule();
        module.send(sender, sendManager);

        assertEquals(1, sender.sent.size());
        assertEquals(2, ((AKSpeak) sender.sent.get(0)).getChannel());
        receiver.agentInfo.setHeard(sender.sent);
        module.receive(receiver, receiveManager);
        var receiverTool = toolFor(receiver);
        receiverTool.updateInfo(receiveManager);
        List<MessageFireBrigade> reports = receiverTool.getReceivedMessages(MessageFireBrigade.class);
        assertEquals(1, reports.size());
        assertEquals(victim, reports.get(0).getTargetID());
        assertEquals(fire.getID(), reports.get(0).getAgentID());
    }

    @Test void rescueReportUsesVoiceWhenMapHasNoRadio() {
        var model = new StandardWorldModel();
        var fire = new FireBrigade(new EntityID(1));
        var ambulance = new AmbulanceTeam(new EntityID(2));
        model.addEntity(fire);
        model.addEntity(ambulance);
        fire.setPosition(new EntityID(10));
        var scenario = scenario();
        var sender = new RadioAgent(fire.getID(), model, scenario);
        var receiver = new RadioAgent(ambulance.getID(), model, scenario);
        var sendManager = subscribed(sender);
        var receiveManager = subscribed(receiver);
        assertEquals(0, sendManager.getChannels().length);

        var victim = new EntityID(100);
        sendManager.addMessage(new MessageFireBrigade(true, fire, MessageFireBrigade.ACTION_RESCUE, victim));
        sendManager.coordinateMessages(sender.agentInfo, sender.worldInfo, scenario);
        var module = new StandardCommunicationModule();
        module.send(sender, sendManager);
        assertEquals(1, sender.sent.size());
        assertEquals(0, ((AKSpeak) sender.sent.get(0)).getChannel());
        receiver.agentInfo.setHeard(sender.sent);
        module.receive(receiver, receiveManager);
        var report = assertInstanceOf(MessageFireBrigade.class, receiveManager.getReceivedMessageList().get(0));
        assertFalse(report.isRadio());
        assertEquals(victim, report.getTargetID());
    }

    @Test void reinforcementRequestAndAcknowledgmentSurviveTeamRadio() throws ReflectiveOperationException {
        var model = new StandardWorldModel();
        var lead = new FireBrigade(new EntityID(1));
        var helper = new FireBrigade(new EntityID(2));
        var site = new Building(new EntityID(10));
        model.addEntity(lead);
        model.addEntity(helper);
        model.addEntity(site);
        var scenario = scenario(32);
        var leader = new RadioAgent(lead.getID(), model, scenario);
        var responder = new RadioAgent(helper.getID(), model, scenario);
        var leadManager = subscribed(leader);
        var helpManager = subscribed(responder);
        var module = new StandardCommunicationModule();
        var leadTool = teamTool(leader, leadManager);
        var helpTool = teamTool(responder, helpManager);
        EntityID victim = new EntityID(100);
        leadTool.addMessage(new FireReinforcementMessage(lead.getID(), helper.getID(), site.getID(),
                victim, 12, 13, false));
        leadManager.coordinateMessages(leader.agentInfo, leader.worldInfo, scenario);
        module.send(leader, leadManager);
        responder.agentInfo.setHeard(leader.sent);
        module.receive(responder, helpManager);
        helpTool.updateInfo(helpManager);
        var request = helpTool.getReceivedMessages(FireReinforcementMessage.class).get(0);
        assertEquals(helper.getID(), request.helper());
        assertEquals(victim, request.victim());
        assertEquals(12, request.work());
        assertEquals(13, request.digBy());
        assertFalse(request.accepted());

        helpTool.addMessage(request.accept());
        helpManager.coordinateMessages(responder.agentInfo, responder.worldInfo, scenario);
        module.send(responder, helpManager);
        leader.agentInfo.setHeard(responder.sent);
        module.receive(leader, leadManager);
        leadTool.updateInfo(leadManager);
        var reply = leadTool.getReceivedMessages(FireReinforcementMessage.class).get(0);
        assertTrue(reply.accepted());
        assertTrue(request.matches(reply));
    }

    private static MessageManageTool teamTool(RadioAgent agent, MessageManager manager) throws ReflectiveOperationException {
        var tool = toolFor(agent);
        var encoder = new EncoderDecoderTool();
        Field world = EncoderDecoderTool.class.getDeclaredField("worldInfo");
        world.setAccessible(true);
        world.set(encoder, agent.worldInfo);
        Field logger = EncoderDecoderTool.class.getDeclaredField("logger");
        logger.setAccessible(true);
        logger.set(encoder, Logger.getLogger("rescue-communication-test"));
        encoder.preparate();
        set(tool, "edt", encoder);
        agent.agentInfo.setTime(1);
        tool.updateInfo(manager);
        agent.agentInfo.setTime(5);
        return tool;
    }

    private static final class RadioAgent extends PlatoonFire {
        final EntityID id;
        final List<Command> sent = new ArrayList<>();

        RadioAgent(EntityID id, StandardWorldModel model, ScenarioInfo scenario) {
            super(null, "test", false, false, null, null);
            this.id = id;
            agentInfo = new AgentInfo(this, model);
            agentInfo.setTime(5);
            worldInfo = new WorldInfo(model);
            scenarioInfo = scenario;
        }

        @Override public EntityID getID() { return id; }

        @Override public void send(Message[] messages) {
            for (Message message : messages) sent.add((Command) message);
        }
    }

    private static ScenarioInfo scenario(int... bandwidths) {
        Config config = new Config();
        config.setIntValue("comms.channels.count", bandwidths.length + 1);
        config.setIntValue("comms.channels.max.platoon", 1);
        config.setIntValue("comms.channels.0.messages.size", 64);
        for (int index = 0; index < bandwidths.length; index++) {
            config.setIntValue("comms.channels." + (index + 1) + ".bandwidth", bandwidths[index]);
        }
        return new ScenarioInfo(config);
    }

    private static MessageManager subscribed(RadioAgent agent) {
        var manager = new MessageManager();
        manager.registerMessageBundle(new StandardMessageBundle());
        new HFUTChannelSubscriber().subscribe(agent.agentInfo, agent.worldInfo, agent.scenarioInfo, manager);
        manager.setIsSubscribed(true);
        manager.setMessageCoordinator(new HFUTMessageCoordinator());
        return manager;
    }

    private static MessageManageTool toolFor(RadioAgent agent) throws ReflectiveOperationException {
        var tool = new MessageManageTool();
        set(tool, "agentInfo", agent.agentInfo);
        set(tool, "logger", Logger.getLogger("rescue-communication-test"));
        return tool;
    }

    private static void set(MessageManageTool tool, String name, Object value) throws ReflectiveOperationException {
        field(name).set(tool, value);
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = MessageManageTool.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
