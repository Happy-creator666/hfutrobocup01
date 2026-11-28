package hfutinvincible.mock;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.component.communication.ChannelSubscriber;
import rescuecore2.standard.entities.StandardEntityURN;

import java.util.Comparator;
import java.util.stream.IntStream;

/** All field agents subscribe to the same radio channels in bandwidth order. */
public class HFUTChannelSubscriber extends ChannelSubscriber {
    @Override
    public void subscribe(AgentInfo agentInfo, WorldInfo worldInfo, ScenarioInfo scenarioInfo,
                          MessageManager messageManager) {
        if (messageManager.getIsSubscribed()) return;
        int slots = isPlatoonAgent(agentInfo)
                ? scenarioInfo.getCommsChannelsMaxPlatoon() : scenarioInfo.getCommsChannelsMaxOffice();
        int[] channels = IntStream.range(1, scenarioInfo.getCommsChannelsCount())
                .boxed()
                .filter(channel -> scenarioInfo.getCommsChannelBandwidth(channel) > 0)
                .sorted(Comparator.comparingInt(scenarioInfo::getCommsChannelBandwidth).reversed()
                        .thenComparingInt(Integer::intValue))
                .limit(slots)
                .mapToInt(Integer::intValue)
                .toArray();
        messageManager.subscribeToChannels(channels);
    }

    protected boolean isPlatoonAgent(AgentInfo agentInfo) {
        StandardEntityURN type = agentInfo.me().getStandardURN();
        return type == StandardEntityURN.FIRE_BRIGADE
                || type == StandardEntityURN.POLICE_FORCE
                || type == StandardEntityURN.AMBULANCE_TEAM;
    }
}
