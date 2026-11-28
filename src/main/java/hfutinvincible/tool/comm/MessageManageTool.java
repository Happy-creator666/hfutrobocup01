package hfutinvincible.tool.comm;

import adf.core.agent.action.Action;
import adf.core.agent.communication.MessageManager;
import adf.core.agent.communication.standard.bundle.StandardMessage;
import adf.core.agent.develop.DevelopData;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.module.ModuleManager;
import adf.core.component.communication.CommunicationMessage;
import com.google.common.collect.Streams;
import hfutinvincible.Tuple2;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.message.*;
import hfutinvincible.tool.*;
import hfutinvincible.tool.building.BuildingBrokennessTool;
import hfutinvincible.tool.building.RefugeConditionTool;
import hfutinvincible.tool.edge.AreaPassableTool;
import hfutinvincible.tool.human.*;
import hfutinvincible.tool.misc.OptionsTool;
import hfutinvincible.tool.partition.Partition;
import hfutinvincible.tool.partition.StaticPartitionTool;
import org.apache.log4j.Logger;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@HfutTool
@AgentType({PoliceForce.class, AmbulanceTeam.class, FireBrigade.class})
public class MessageManageTool implements LifeCycle {

    @Autowired private AgentInfo agentInfo;
    @Autowired private WorldInfo worldInfo;
    @Autowired private Logger logger;

    /** 本周期收到的所有消息 */
    private final List<CommunicationMessage> receivedMessages;

    /**
     * 消息分类缓存，注意 value 类型是 {@literal List<HFUTMessage>}，因此取用时需先根据 key 做转换
     */
    private final Map<Class<? extends CommunicationMessage>, List<CommunicationMessage>> receivedMessageCache;

    /**
     * 官方提供的消息管理器，在第一次 {@code updateInfo} 时获得
     */
    private MessageManager messageManager;

    private Boolean isDominant;
    private final List<BaseMessage> messagesToSendByRadio;
    private final List<BaseMessage> messagesToSendByVoice;

    private final Params params = new Params(getClass().getSimpleName());

    // Tools
    @Autowired
    private HumanPositionTool humanPositionTool;
    @Autowired
    private BuriednessTool buriednessTool;
    @Autowired
    private StuckInfoTool stuckInfoTool;
    @Autowired
    private TimeToDeadTool timeToDeadTool;
    @Autowired
    private BuildingBrokennessTool buildingBrokennessTool;
    @Autowired
    private RefugeConditionTool refugeConditionTool;
    @Autowired
    private AreaPassableTool areaPassableTool;
    @Autowired
    private UnavailableTargetTool unavailableTargetTool;
    @Autowired
    private StaticPartitionTool staticPartitionTool;
    @Autowired
    private EncoderDecoderTool edt;
    @Autowired
    private PropertyManageTool propertyManageTool;


    public MessageManageTool(){
        this.receivedMessages = new ArrayList<>();
        this.messagesToSendByRadio = new ArrayList<>();
        this.messagesToSendByVoice = new ArrayList<>();

        // 先为每个消息类都初始化一个空消息列表
        this.receivedMessageCache = new HashMap<>();
        HFUTMessageBundle.messageClasses
                .forEach(m -> this.receivedMessageCache.put(m , new ArrayList<>()));

    }

    @Override
    public void updateInfo(MessageManager messageManager) {
        logger.info("---------------------Time" + agentInfo.getTime() + " updateInfo start--------------------");

        int time = agentInfo.getTime();
        if (time == 1) HFUTMessageBundle.registerTeamMessages(messageManager);

        /*// 对所有消息解码
        for (BaseMessage message : getReceivedMessageList()) {
            try {
                message.decode(edt);
                logger.info("Received " + message);
            } catch (DecodingException e) {
                logger.info("Failed to decode " + message + "\n" + e);
            }
        }*/


        this.isDominant = null;
        this.messageManager = messageManager;
        // 清空消息记录
        this.receivedMessages.clear();
        this.receivedMessageCache.values().forEach(List::clear);
        // 获得并解码消息
        this.getAndDecodeMessages();
    }

    @Override
    public void afterCalc(CalcContext context) {

        Action resultAction = context.getResultAction();
        Area targetArea = context.getTarget();
        List<EntityID> targetPath = context.getTargetPath();

        this.messagesToSendByRadio.clear(); // 清空
        this.messagesToSendByVoice.clear();
        sendMeConditionMessageByRadioAndVoice(targetArea == null ? null : targetArea.getID());
        if (targetPath != null)
            sendMeTargetPathMessageByVoice(targetPath);
        else logger.info("targetPath=" + targetPath);
        if (isDominant()) {// 如果我是 dominant agent，则发送我所看到的发生变化的 cv 的信息
            logger.info("I am dominator.");
            sendCvConditionMessages();
        }
        sendAreaEdgePairsPassableMessages();
        sendBuildingBrokennessInSight();
        sendRefugeConditionsInSight();
        sendTargetBlockMessageByRadioAndVoice();
        sendNoBuriedOrHurtMessages();

        // 编码
        this.messagesToSendByRadio.stream()
                .filter(Objects::nonNull)
                .forEach(this::addMessage);

        StringBuilder sb = new StringBuilder();
        sb.append("Added radio messages=[\n");
        for (BaseMessage message : getMessagesToSendByRadio()) {
            sb.append(message);
            sb.append("\t\t raw bits: " + message.getData() + '\n');
        }
        sb.append("]\n");
        logger.info(sb);


        sb.setLength(0); // clear
        if (!this.messagesToSendByVoice.isEmpty()) {
            sb.append("Added voice messages=[\n");
            this.messagesToSendByVoice.stream()
                    .filter(Objects::nonNull)
                    .forEach(this::addMessage);

            for (BaseMessage message : this.messagesToSendByVoice) {
                sb.append(message);
                sb.append("\t\t raw bits: " + message.getData() + '\n');
            }
            sb.append("]\n");
            logger.info(sb);
            // 将 voice message 打包为一个大 message
//                this.messagesToSendByVoice.forEach(voiceMessage -> {
////                    sb.append(voiceMessage);
////                    sb.append('\n');
//                   try{
//                       voiceMessage.encode(propertyManageTool);
//                       sb.append("\t\t raw bits: " + voiceMessage.rawBitsArray + '\n');
//                       messageManager.addMessage(voiceMessage);
//                       sb.append("]\n");
//                       logger.info(sb);
//                   }catch (Exception e){
//                       logger.error("Cannot encode message " + voiceMessage + "\n " + e);
//                   }
//                });
//                var packedVoiceMessage = new PackedVoiceMessage(
//                        false, scenarioInfo.getVoiceMessagesSize(), this.messagesToSendByVoice.toArray(new HFUTMessage[0]));
//                try {
//                    packedVoiceMessage.encode(propertyManageTool);
//                    sb.append("\t\t raw bits: " + packedVoiceMessage.rawBitsArray + '\n');
//                    messageManager.addMessage(packedVoiceMessage);
//                    sb.append("]\n");
//                    logger.info(sb);
//                } catch (Exception e) {
//                    logger.error("Cannot encode message " + packedVoiceMessage + "\n " + e);
//                }
        }

        logger.info("---------------------Time" + agentInfo.getTime() + " afterCalc end--------------------\n");
    }

    /**
     * 发送一条消息
     */
    public void addMessage(BaseMessage message) {
        try {
            message.encode(edt); // 添加消息前先编码
            this.messageManager.addMessage(message);
            logger.info("Send " + message);
        } catch (EncodingException e) {
            logger.info("Failed to encode " + message + "\n" + e);
        }
    }

    /**
     * 获得本周期受到的所有消息
     */
    @SuppressWarnings("unchecked")
    public List<BaseMessage> getReceivedMessageList() {
        return (List<BaseMessage>) (Object) this.messageManager.getReceivedMessageList();
    }

    /**
     * 获得本周期收到的所有指定类型的 Messages
     */
    @SuppressWarnings("unchecked")
    public <T extends CommunicationMessage> List<T> getReceivedMessages(Class<T> type) {
/*// 如果逻辑正确，下面被注释的检查是不必要的
//        if (this.receivedMessages == null)
//            this.getAndDecodeMessages();
        List<CommunicationMessage> ret = this.messageManager.getReceivedMessageList(type);
        if (ret == null) {
            return this.getReceivedMessageList().stream()
                    .filter(m -> type.isAssignableFrom(m.getClass()))
                    .map(type::cast)
                    .toList();
        }
        return (List<T>) ret; // 转换为指定类型*/

        // 如果逻辑正确，下面被注释的检查是不必要的
//        if (this.receivedMessages == null)
//            this.getAndDecodeMessages();
        List<CommunicationMessage> ret = this.receivedMessageCache.get(type);
        if (ret == null) {
            return receivedMessages.stream()
                    .filter(m -> type.isAssignableFrom(m.getClass()))
                    .map(type::cast)
                    .toList();
        }
        return (List<T>) ret; // 转换为指定类型
    }


    //////////////
    /**
     * 不在 at 上认为处于支配地位
     */
    private boolean isDominant() {
        EntityID posId = agentInfo.getPosition();
        return !(worldInfo.getEntity(posId) instanceof AmbulanceTeam);
    }

    /**
     * 发送 unavailabletMessage
     * @see {@link #sendTargetBlockMessageByRadioAndVoice()}
     */
    private void sendNoBuriedOrHurtMessages() {
        // 消防报告现场无被埋者，救护报告现场无伤员
        UnavailableType myType = agentInfo.me() instanceof AmbulanceTeam
                ? UnavailableType.noHurtDefinitely
                : UnavailableType.noBuried;

        List<Tuple2<EntityID, UnavailableType>> unavailableTargetAndTypes = unavailableTargetTool
                .getAllUnavailableTargetAndTypesFromMyself(myType);

        Partition<EntityID> myAssignedPartition = staticPartitionTool.getAssignedPartition();
        for (Tuple2<EntityID, UnavailableType> t : unavailableTargetAndTypes) {
            EntityID targetId = t.e0;
            UnavailableType unavailableType = t.e1;
            boolean observedThisCycle = unavailableTargetTool.isUnavailableTargetISee(targetId);
            // Only send new fire observations. Relaying old reports would keep retry timers alive.
            if (unavailableType == UnavailableType.noBuried && !unavailableTargetTool.observedNoBuriedThisCycle(targetId)) continue;
            // 如果是这个周期我看到的 unavailable target，发 radio message
            if (observedThisCycle) {
                UnavailableMessage radioMessage = new UnavailableMessage(true, targetId, unavailableType);
                messagesToSendByRadio.add(radioMessage);
            }
            // 我所在分区内，我知道的所有 unavailable targets 通过声音发送
            if (myAssignedPartition.contains(targetId)) {
                UnavailableMessage voiceMessage = new UnavailableMessage(false, targetId, unavailableType);
                messagesToSendByVoice.add(voiceMessage);
            }
        }
    }

    /**
     * 发送因堵住而无法到达的目标
     */
    void sendTargetBlockMessageByRadioAndVoice() {
        Human me = (Human) agentInfo.me();
        EntityID meId = agentInfo.getID();
        EntityID mePosId = this.humanPositionTool.getPosition(meId);
        if (mePosId == null) return;
        if (me instanceof PoliceForce) // 警察不发 TargetBlockMessage
            return;

        Partition<EntityID> myAssignedPartition = staticPartitionTool.getAssignedPartition();
        var blockedTargets = unavailableTargetTool.getAllUnavailableTargets(UnavailableType.block)
                .map(id -> Tuple2.of(id, earliestKnownDeadline(id)))
                .sorted(Comparator.<Tuple2<EntityID, Integer>>comparingInt(pair -> pair.e1)
                        .thenComparingInt(pair -> pair.e0.getValue()))
                .map(pair -> pair.e0)
                .toList();
        blockedTargets.stream().filter(unavailableTargetTool::isUnavailableTargetISee)
                .limit(params.getInt("targetBlockMessageByRadioNumPerTimestep"))
                .map(target -> new TargetBlockMessage(true, meId, mePosId, target))
                .forEach(messagesToSendByRadio::add);
        blockedTargets.stream().filter(myAssignedPartition::contains)
                .limit(params.getInt("targetBlockMessageByVoiceNumPerTimestep"))
                .map(target -> new TargetBlockMessage(false, meId, mePosId, target))
                .forEach(messagesToSendByVoice::add);
    }

    private int earliestKnownDeadline(EntityID areaId) {
        return humanPositionTool.getHumanIdsOnArea(areaId).stream()
                .map(timeToDeadTool::getTimeToDeadNowEstimate)
                .filter(Objects::nonNull)
                .filter(remaining -> remaining > 0)
                .mapToInt(Integer::intValue)
                .min().orElse(Integer.MAX_VALUE);
    }

    private int remainingLifeForReport(EntityID humanId) {
        Integer remaining = timeToDeadTool.getTimeToDeadNowEstimate(humanId);
        return remaining == null || remaining < 0 ? OptionsTool.KERNEL_TIMESTEPS : remaining;
    }

    /**
     * 发送自己的情况
     * @param targetAreaId 目标 Area 的 EntityID
     */
    private void sendMeConditionMessageByRadioAndVoice(@Nullable EntityID targetAreaId) {
        EntityID meId = agentInfo.getID();
        EntityID mePosId = this.humanPositionTool.getPosition(meId);
        if (mePosId == null) return;
        StandardEntity mePos = worldInfo.getEntity(mePosId);
        // 我被装在 AT 上，我就不发消息了
        if (mePos instanceof AmbulanceTeam)
            return;
        if (mePos == null) return;
        int timeToDead = remainingLifeForReport(meId);
        Integer buriedness = this.buriednessTool.getBuriedness(meId);
        if (buriedness == null) return;
        StuckType stuckType = this.stuckInfoTool.getStuckType(meId);
        if (stuckType == null) return;

        AgentConditionMessage radioMessage = new AgentConditionMessage(
                meId,
                true,
                mePos,
                timeToDead,
                buriedness,
                stuckType,
                targetAreaId);
        messagesToSendByRadio.add(radioMessage);
        AgentConditionMessage voiceMessage = new AgentConditionMessage(
                meId,
                false,
                mePos,
                timeToDead,
                buriedness,
                stuckType,
                targetAreaId);
        messagesToSendByVoice.add(voiceMessage);
    }

    /**
     * 通过声音发送我的目标 path
     */
    private void sendMeTargetPathMessageByVoice(@Nonnull List<EntityID> targetPath) {
        EntityID meId = agentInfo.getID();
        TargetPathMessage voiceMessage = new TargetPathMessage(meId, targetPath);
        messagesToSendByVoice.add(voiceMessage);
    }

    /**
     * 发送视野内改变的 cv 的信息
     */
    private void sendCvConditionMessages() {

        Streams.concat(this.humanPositionTool.getPosChangedCvIdsInSight().stream(),
                        this.buriednessTool.getBuriednessChangedCvIdsInSight().stream(),
                        this.buriednessTool.getBuriedTargetCvs().stream(),
                        this.stuckInfoTool.getStuckTypeChangedCvIdsInSight().stream(),
                        this.timeToDeadTool.getTimeToDeadChangedCvIdsInSight().stream())
                .distinct()
                .filter(id -> worldInfo.getEntity(id) instanceof Civilian)
                .forEach(cvId -> {
                    EntityID cvPosId = this.humanPositionTool.getPosition(cvId);
                    if (cvPosId == null) return;
                    StandardEntity cvPos = worldInfo.getEntity(cvPosId);
                    if (cvPos == null) return;
                    int timeToDead = remainingLifeForReport(cvId);
                    Integer buriedness = this.buriednessTool.getBuriedness(cvId);
                    if (buriedness == null) return;
                    StuckType stuckType = this.stuckInfoTool.getStuckType(cvId);
                    if (stuckType == null) return;
                    CvConditionMessage radioMessage = new CvConditionMessage(true, cvId, cvPos, timeToDead, buriedness, stuckType);
                    messagesToSendByRadio.add(radioMessage);
                    CvConditionMessage voiceMessage = new CvConditionMessage(false, cvId, cvPos, timeToDead, buriedness, stuckType);
                    messagesToSendByVoice.add(voiceMessage);
                });
    }

    /**
     * 发送视野内通行情况改变的 area 的信息
     */
    private void sendAreaEdgePairsPassableMessages() {
        this.areaPassableTool.getEdgePairInfosToSend()
                .stream()
                .map(p -> new AreaEdgePairPassableMessage(true, p.first(), p.second()))
                .forEach(messagesToSendByRadio::add);

    }

    /**
     * 发送视野内损坏程度改变的建筑的信息
     */
    private void sendBuildingBrokennessInSight() {
        this.buildingBrokennessTool.getBrokennessChangedBuildingIdsInSight()
                .stream()
                .map(buildingId -> {
                    Integer brokenness = this.buildingBrokennessTool.getBuildingBrokenness(buildingId);
                    if (brokenness == null) return null;
                    return new BuildingBrokenMessage(true, buildingId, brokenness);
                })
                .filter(Objects::nonNull)
                .forEach(messagesToSendByRadio::add);
    }

    /**
     * 发送视野内改变的 refuge 情况的信息
     */
    private void sendRefugeConditionsInSight() {
        for (EntityID refugeId : this.refugeConditionTool.getChangedRefugeIdsInSight()) {
            // 此 refuge 一定在我视野范围内，因此可以之间获取
            Refuge refuge = (Refuge) worldInfo.getEntity(refugeId);
            if (refuge == null) continue;
            var radioMessage = new RefugeConditionMessage(true, refuge);
            this.messagesToSendByRadio.add(radioMessage);
            var voiceMessage = new RefugeConditionMessage(false, refuge);
            this.messagesToSendByVoice.add(voiceMessage);
        }
    }

    /**
     * 从 MessageManager 取得本周期收到的所有消息，选出所有 HFUTMessage 并解码，
     * 成功解码的消息加入 this.receivedMessages，无法解码的消息直接丢弃。
     * 同时根据消息类型，分派到 this.receivedMessageCache.
     */
    private void getAndDecodeMessages() {
        List<CommunicationMessage> received = messageManager.getReceivedMessageList();
        StringBuilder sb = new StringBuilder();
        sb.append("Received " + received.size() + " message in total.");
        sb.append("\n");
        for (CommunicationMessage message : received) { // 处理来自 Agent 的消息
            if (message instanceof BaseMessage hfutMessage) {
                // 将打包的声音信息解包
                if (message instanceof PackedVoiceMessage packedVoiceMessage) {
                    boolean err = false;
                    try {
                        packedVoiceMessage.decode(edt);
                    } catch (Exception e) {
                        //logger.error("Failed to decode " + packedVoiceMessage + "\n" + e);
                        err = true;
                    }
                    if (!err) {
                        for (BaseMessage innerMessage : packedVoiceMessage.getMessages()) {
                            this.receivedMessages.add(innerMessage);
                            this.receivedMessageCache.get(innerMessage.getClass())
                                    .add(innerMessage);
                            sb.append("Received " + innerMessage + " // from Voice!!!!  TTL=" + innerMessage.getTTL());
                            sb.append("\n");
                        }
                    }
                } else {
                    boolean err = false;
                    try {
                        hfutMessage.decode(edt);
                    } catch (Exception e) {
                        //logger.error("Failed to decode " + hfutMessage + "\n" + e);
                        err = true;
                    }
                    if (!err) {
                        if (hfutMessage instanceof FireReinforcementMessage reinforcement
                                && !reinforcement.getSenderID().equals(reinforcement.accepted()
                                    ? reinforcement.helper() : reinforcement.requester())) continue;
                        this.receivedMessages.add(hfutMessage);
                        this.receivedMessageCache.get(hfutMessage.getClass()).add(hfutMessage);
                        sb.append("Received " + hfutMessage + " // from Radio!!!!");
                        sb.append("\n");
                    }
                }
            } else if (message instanceof StandardMessage) {
                this.receivedMessages.add(message);
                this.receivedMessageCache.computeIfAbsent(message.getClass(), type -> new ArrayList<>()).add(message);
                logger.debug(message);
            } else logger.error("Invalid message " + message);
        }
        sb.append("]\n");
        logger.info(sb);
    }

    /**
     * 获得本周期收到的所有 Messages
     */
    public List<CommunicationMessage> getReceivedMessages() {
// 如果逻辑正确，下面被注释的检查是不必要的
//        if (this.receivedMessages == null)
//            this.getAndDecodeMessages();
        return new ArrayList<>(this.receivedMessages);
    }

    /**
     * 获得本周期要发送的所有 Messages
     */
    @SuppressWarnings("unchecked")
    public List<BaseMessage> getMessagesToSendByRadio() {
        if (this.messageManager == null)
            return null;
        // 使用反射获得 MessageManager 的私有成员 sendMessageList
        Field sendMessageListField;
        try {
            sendMessageListField = MessageManager.class.getDeclaredField("sendMessageList");
            sendMessageListField.setAccessible(true);
            ArrayList<CommunicationMessage> sendMessageList =
                    (ArrayList<CommunicationMessage>) sendMessageListField.get(this.messageManager);
            return sendMessageList.stream()
                    .filter(msg -> msg instanceof BaseMessage)
                    .map(BaseMessage.class::cast)
                    .collect(Collectors.toList());
        } catch (NoSuchFieldException | IllegalAccessException e) {
            logger.error("IMPOSSIBLE!" + e);
            return null;
        }
    }

    /**
     * MessageTool 是否注册了 MessageManager
     */
    public boolean isMessageManagerRegistered() {
        return this.messageManager != null;
    }

    /**
     * generate [lo, hi)
     * @param lo inclusive
     * @param hi exclusive
     */
    private static List<Integer> range(int lo, int hi) {
        return IntStream.range(lo, hi).boxed().toList();
    }

}
