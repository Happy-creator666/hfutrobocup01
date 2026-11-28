package hfutinvincible.message;

import adf.core.agent.communication.standard.bundle.MessageDummy;
import adf.core.agent.communication.standard.bundle.information.MessageFireBrigade;
import adf.core.component.communication.CommunicationMessage;
import hfutinvincible.tool.misc.OptionsTool;

import java.util.Map;

/**
 * 管理消息优先级
 */
public class MessagePriority {

    public static final Map<Class<?>, Integer> priority = Map.ofEntries(
            //Map.entry(BaseMessage.class, 11),
            Map.entry(MessageDummy.class, 11),
            Map.entry(AreaEdgePairPassableMessage.class, 10),
            Map.entry(RefugeConditionMessage.class, 6),
            Map.entry(BuildingBrokenMessage.class, 5),
            Map.entry(TargetPathMessage.class, 4),
            Map.entry(TargetBlockMessage.class, -2),
            Map.entry(FireReinforcementMessage.class, -2),
            Map.entry(UnavailableMessage.class, 2),
            //Map.entry(AgentPosAreaMessage.class, 2),
            Map.entry(AgentConditionMessage.class, 1),
            Map.entry(CvConditionMessage.class, 0),
            Map.entry(PackedVoiceMessage.class, 0)
    );


    public static int getPriority(CommunicationMessage message) {
        if (message instanceof CvConditionMessage civilian && civilian.getBuriedness() == 0
                && civilian.getTimeToDead() > 0 && civilian.getTimeToDead() < OptionsTool.KERNEL_TIMESTEPS) return -3;
        if (message instanceof MessageFireBrigade fire && fire.getAction() == MessageFireBrigade.ACTION_RESCUE) return -1;
        return priority.getOrDefault(message.getClass(), 4);
    }
}
