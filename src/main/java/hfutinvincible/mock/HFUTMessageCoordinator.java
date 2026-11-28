package hfutinvincible.mock;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.communication.standard.bundle.StandardMessage;
import adf.core.agent.communication.standard.bundle.information.MessageFireBrigade;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.component.communication.CommunicationMessage;
import adf.core.component.communication.MessageCoordinator;
import hfutinvincible.message.BaseMessage;
import hfutinvincible.message.HFUTMessageBundle;
import hfutinvincible.message.MessagePriority;
import rescuecore2.standard.entities.StandardEntityURN;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class HFUTMessageCoordinator extends MessageCoordinator {
    private static final int VOICE_ESCAPE = 0x41;
    private int teamSize;

    @Override
    public void coordinate(AgentInfo agentInfo, WorldInfo worldInfo, ScenarioInfo scenarioInfo,
                           MessageManager messageManager, ArrayList<CommunicationMessage> sendMessageList,
                           List<List<CommunicationMessage>> channelSendMessageList) {
        // Centres do not run MessageManageTool, but still hear team messages.
        HFUTMessageBundle.registerTeamMessages(messageManager);
        if (sendMessageList.isEmpty()) return;
        if (teamSize == 0) {
            teamSize = Math.max(1, worldInfo.getEntitiesOfType(StandardEntityURN.AMBULANCE_TEAM,
                    StandardEntityURN.FIRE_BRIGADE, StandardEntityURN.POLICE_FORCE,
                    StandardEntityURN.AMBULANCE_CENTRE, StandardEntityURN.FIRE_STATION,
                    StandardEntityURN.POLICE_OFFICE).size());
        }
        int[] channels = messageManager.getIsSubscribed() ? messageManager.getChannels() : new int[0];
        int radioCount = Math.min(channels.length, scenarioInfo.getCommsChannelsMaxPlatoon());
        int[] radioRemaining = new int[radioCount];
        for (int i = 0; i < radioCount; i++) {
            radioRemaining[i] = scenarioInfo.getCommsChannelBandwidth(channels[i]) / teamSize;
        }

        var messages = sendMessageList.stream().filter(HFUTMessageCoordinator::isTeamMessage)
                .map(StandardMessage.class::cast)
                .sorted(Comparator.comparingInt(MessagePriority::getPriority))
                .toList();
        Set<String> radioKeys = new HashSet<>();
        Set<String> voiceKeys = new HashSet<>();
        int voiceRemaining = scenarioInfo.getVoiceMessagesSize();
        for (StandardMessage message : messages) {
            String key = message.getCheckKey();
            if (message.isRadio()) {
                if (radioKeys.contains(key)) continue;
                int bytes = 1 + message.toByteArray().length;
                boolean urgent = MessagePriority.getPriority(message) < 0;
                int slot = chooseRadio(channels, radioRemaining, bytes, urgent, scenarioInfo, channelSendMessageList);
                if (slot >= 0) {
                    channelSendMessageList.get(channels[slot]).add(message);
                    radioRemaining[slot] = Math.max(0, radioRemaining[slot] - bytes);
                    radioKeys.add(key);
                    continue;
                }
            }
            if (!voiceKeys.contains(key) && voiceRemaining > 0) {
                int bytes = voiceBytes(messageManager, message);
                if (bytes <= voiceRemaining) {
                    channelSendMessageList.get(0).add(message);
                    voiceKeys.add(key);
                    voiceRemaining -= bytes;
                }
            }
        }
    }

    private static boolean isTeamMessage(CommunicationMessage message) {
        return message instanceof BaseMessage || message instanceof MessageFireBrigade fire
                && fire.getAction() == MessageFireBrigade.ACTION_RESCUE;
    }

    private static int chooseRadio(int[] channels, int[] remaining, int bytes, boolean urgent,
                                   ScenarioInfo scenarioInfo, List<List<CommunicationMessage>> queues) {
        for (int i = 0; i < remaining.length; i++) {
            if (bytes <= remaining[i]) return i;
        }
        if (urgent) {
            // A low-bandwidth map can give each agent a share smaller than one complete packet.
            for (int i = 0; i < remaining.length; i++) {
                int channel = channels[i];
                if (queues.get(channel).isEmpty() && bytes <= scenarioInfo.getCommsChannelBandwidth(channel)) return i;
            }
        }
        return -1;
    }

    private static int voiceBytes(MessageManager manager, StandardMessage message) {
        byte[] payload = message.toByteArray();
        int header = (manager.getMessageClassIndex(message) << 3) | (message.getTTL() & 7);
        int bytes = payload.length + 2; // Class/TTL header and end-of-message marker.
        if (header == VOICE_ESCAPE) bytes++;
        for (byte value : payload) {
            if (value == VOICE_ESCAPE) bytes++;
        }
        return bytes;
    }
}
