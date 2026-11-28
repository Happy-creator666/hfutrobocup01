package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.develop.DevelopData;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.ScenarioInfo;
import adf.core.agent.info.WorldInfo;
import adf.core.agent.module.ModuleManager;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.message.AgentConditionMessage;
import hfutinvincible.message.CvConditionMessage;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.UnavailableTargetTool;
import hfutinvincible.tool.comm.MessageManageTool;
import hfutinvincible.tool.misc.OptionsTool;
import org.apache.log4j.Logger;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.ChangeSet;
import rescuecore2.worldmodel.EntityID;
import rescuecore2.worldmodel.properties.IntProperty;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

@HfutTool
@AgentType({AmbulanceTeam.class, PoliceForce.class, FireBrigade.class})
public class TimeToDeadTool implements LifeCycle {
    public Map<EntityID, TimeToDeadRecord> recordMap;
    private Set<EntityID> timeToDeadChangedCvIdsInSight;
    //TODO 尝试的修改方式需要通过测试判断正误
    private Params params;

    @Autowired
    AgentInfo agentInfo;
    @Autowired
    WorldInfo worldInfo;
    @Autowired
    ScenarioInfo scenarioInfo;
    @Autowired
    ModuleManager moduleManager;
    @Autowired
    DevelopData developData;
    @Autowired
    Logger logger;
    //Tools
    @Autowired
    MessageManageTool messageManageTool;
    @Autowired
    HumanPositionTool humanPositionTool;
    @Autowired
    StuckInfoTool stuckInfoTool;
    @Autowired
    UnavailableTargetTool unavailableTargetTool;

    public TimeToDeadTool(){
        this.recordMap = new HashMap<>();
        this.timeToDeadChangedCvIdsInSight = new HashSet<>();
        //
        this.params = new Params(getClass().getSimpleName());
    }

    @Override
    @After({"MessageManageTool","HumanPositionTool","StuckInfoTool","UnavailableTargetTool"})
    public void updateInfo(MessageManager messageManager) {
        int time = agentInfo.getTime();
        ChangeSet observations = worldInfo.getChanged();
        timeToDeadChangedCvIdsInSight.clear();
        observations.getChangedEntities().stream()
                .map(worldInfo::getEntity)
                .filter(Human.class::isInstance)
                .map(Human.class::cast)
                .forEach(human -> observeHealth(human, observations, time));

        messageManageTool.getReceivedMessages(AgentConditionMessage.class)
                .forEach(m -> updateTimeToDead(
                        m.getAgentId(),
                        m.getTimeToDead(),
                        time - 1,
                        m.isRadio() ? InfoSource.FROM_RADIO : InfoSource.FROM_VOICE
                ));

        messageManageTool.getReceivedMessages(CvConditionMessage.class)
                .forEach(m -> updateTimeToDead(
                        m.getCvId(),
                        m.getTimeToDead(),
                        time - 1,
                        m.isRadio() ? InfoSource.FROM_RADIO : InfoSource.FROM_VOICE
                ));
    }

    private void observeHealth(Human human, ChangeSet observations, int time) {
        EntityID id = human.getID();
        var hpChange = observations.getChangedProperty(id, human.getHPProperty().getURN());
        if (!(hpChange instanceof IntProperty hp) || !hp.isDefined() || hp.getValue() < 0) return;
        if (hp.getValue() == 0) {
            updateTimeToDead(id, 0, time, InfoSource.WITNESS);
            return;
        }

        var damageChange = observations.getChangedProperty(id, human.getDamageProperty().getURN());
        if (!(damageChange instanceof IntProperty observedDamage) || !observedDamage.isDefined()
                || observedDamage.getValue() < 0) return;
        int damage = observedDamage.getValue();
        // The simulator rounds observed damage. Retain the existing estimate for a stationary civilian.
        if (damage == 0 && human instanceof Civilian && !stuckInfoTool.isStuck(id)
                && (!human.isBuriednessDefined() || human.getBuriedness() == 0)
                && humanPositionTool.getStayCount(id) > params.getInt("hurtStayCountThreshold")) {
            damage = scenarioInfo.getPerceptionLosPrecisionDamage();
        }
        int horizon = OptionsTool.KERNEL_TIMESTEPS;
        int remaining = damage > 0 ? Math.min(horizon, 1 + (hp.getValue() - 1) / damage) : horizon;
        updateTimeToDead(id, remaining, time, InfoSource.WITNESS);
    }
    /**
     * 查询一个人还可存活时间的最新记录（不是本周期的）
     * @param humanId 要查询的人的 EntityId
     * @return null，不知道；否则为此人还能活的周期数最新记录（不是本周期的）
     */
    @Nullable
    public Integer getLatestTimeToDead(@Nonnull EntityID humanId) {
        TimeToDeadRecord record = this.recordMap.get(humanId);
        return record == null
                ? null
                : record.getTimeToDead();
    }

    /**
     * 查询一个人还可存活时间的最新记录，并估计从本周期起还可存活的时间
     * @param humanId 要查询的人的 EntityId
     * @return null 表示未知，0 表示观察或消息报告生命值为零，负数表示先前的存活时间估计已经用完
     */
    @Nullable
    public Integer getTimeToDeadNowEstimate(@Nonnull EntityID humanId) {
        TimeToDeadRecord record = this.recordMap.get(humanId);
        if (record == null)
            return null;
        int timeToDead = record.getTimeToDead();
        if (timeToDead == 0 || timeToDead == OptionsTool.KERNEL_TIMESTEPS) return timeToDead;
        int remaining = timeToDead - Math.max(0, agentInfo.getTime() - record.getLastUpdateTime());
        return remaining == 0 ? -1 : remaining;
    }

    /**
     * 返回最新的关于一个人被卡住的记录的时间
     * <br>
     * 如果不知道这个人的信息，返回 -1
     */
    public int getUpdateTime(@Nonnull EntityID humanId) {
        TimeToDeadRecord record = this.recordMap.get(humanId);
        return record == null
                ? -1
                : record.getLastUpdateTime();
    }

    /**
     * 返回最新的关于一个人被卡住的记录的时间
     * <br>
     * 如果不知道这个人的信息，返回 -1
     */
    @Nullable
    public InfoSource getInfoSource(@Nonnull EntityID humanId) {
        TimeToDeadRecord record = this.recordMap.get(humanId);
        return record == null
                ? null
                : record.getInfoSource();
    }

    /**
     * 获得所有确定受伤了而且没死的人的 EntityID
     */
    @Nonnull
    public Stream<EntityID> getHurtHumanIds() {
        return getHumanIdsIf(timeToDead ->
                timeToDead != null
                        && timeToDead < OptionsTool.KERNEL_TIMESTEPS
                        && timeToDead > 0
        );
    }

    public boolean isHurt(EntityID humanId) {
        Integer timeToDead = getTimeToDeadNowEstimate(humanId);
        return timeToDead != null
                && timeToDead < OptionsTool.KERNEL_TIMESTEPS
                && timeToDead > 0;
    }

    /**
     * 返回 TimeToDead 属性满足给定谓词的 EntityIDs
     * @param timeToDeadPredicate 关于 TimeToDead 的谓词
     */
    @Nonnull
    public Stream<EntityID> getHumanIdsIf(Predicate<Integer> timeToDeadPredicate) {
        return this.recordMap.entrySet()
                .stream()
                .filter(e -> {
                    Integer timeToDead = e.getValue().getTimeToDead();
                    return timeToDeadPredicate.test(timeToDead);
                })
                .map(Map.Entry::getKey);
    }

    /**
     * 返回本周期视野范围内存活时间改变的所有 Civilian 的 EntityID
     */
    @Nonnull
    public Set<EntityID> getTimeToDeadChangedCvIdsInSight() {
        return timeToDeadChangedCvIdsInSight;
    }

    private void updateTimeToDead(
            @Nonnull EntityID humanId,
            int timeToDead,
            int time,
            @Nonnull InfoSource infoSource
    ) {
        if (!(worldInfo.getEntity(humanId) instanceof Human human)
                || time < 0 || timeToDead < 0 || timeToDead > OptionsTool.KERNEL_TIMESTEPS) return;
        // The wire horizon represents both known long survival and missing health information.
        // A local observation (such as damage=0) can record the horizon with a valid timestamp.
        if (infoSource.isFromMessage() && timeToDead == OptionsTool.KERNEL_TIMESTEPS) return;
        TimeToDeadRecord record = this.recordMap.get(humanId);
        if (record != null && (time < record.getLastUpdateTime()
                || time == record.getLastUpdateTime() && !preferForSameRound(infoSource, timeToDead, record))) return;

        if (human instanceof Civilian && infoSource == InfoSource.WITNESS
                && (record == null || record.getTimeToDead() != timeToDead)) {
            timeToDeadChangedCvIdsInSight.add(humanId);
        }
        String previous = logger.isInfoEnabled() ? String.valueOf(record) : null;
        if (record == null) {
            record = new TimeToDeadRecord();
            recordMap.put(humanId, record);
        }
        record.setTimeToDead(timeToDead);
        record.setLastUpdateTime(time);
        record.setInfoSource(infoSource);
        if (logger.isInfoEnabled()) {
            logger.info("update: humanId=" + human + ", from=" + previous + ", to=" + record);
        }
    }

    private boolean preferForSameRound(InfoSource source, int life, TimeToDeadRecord previous) {
        int priority = sourcePriority(source);
        int previousPriority = sourcePriority(previous.getInfoSource());
        return priority > previousPriority || (priority == previousPriority && life < previous.getTimeToDead());
    }

    private int sourcePriority(InfoSource source) {
        return switch (source) {
            case MY_SELF, WITNESS -> 2;
            case FROM_RADIO -> 1;
            case FROM_VOICE -> 0;
        };
    }
}

