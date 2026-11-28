package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.message.TargetPathMessage;
import hfutinvincible.tool.CalcContext;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.comm.MessageManageTool;
import rescuecore2.standard.entities.AmbulanceTeam;
import rescuecore2.standard.entities.FireBrigade;
import rescuecore2.standard.entities.Human;
import rescuecore2.standard.entities.PoliceForce;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.*;

@HfutTool
@AgentType({AmbulanceTeam.class, FireBrigade.class, PoliceForce.class})
public class AgentTargetPathTool implements LifeCycle {
    private static final int PATH_LIFETIME = 5;

    private final Map<EntityID, AgentTargetPathRecord> recordMap = new HashMap<>();
    private final Set<EntityID> policeCoverage = new HashSet<>();
    private final Set<EntityID> readOnlyPoliceCoverage = Collections.unmodifiableSet(policeCoverage);

    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired MessageManageTool messageManageTool;
    @Autowired AgentTargetAreaTool agentTargetAreaTool;

    @Override
    @After({"MessageManageTool", "AgentTargetAreaTool"})
    public void updateInfo(MessageManager messageManager) {
        int time = agentInfo.getTime();
        EntityID self = agentInfo.getID();
        for (TargetPathMessage message : messageManageTool.getReceivedMessages(TargetPathMessage.class)) {
            EntityID id = message.getAgentId();
            if (!self.equals(id)) updateTargetPath(id, message.getPathIds(), time - 1, InfoSource.FROM_VOICE);
        }

        recordMap.entrySet().removeIf(entry -> {
            AgentTargetAreaRecord task = agentTargetAreaTool.recordMap.get(entry.getKey());
            int pathTime = entry.getValue().getLastUpdateTime();
            return time - pathTime > PATH_LIFETIME
                    || task != null && task.getLastUpdateTime() > pathTime && task.getTargetAreaId() == null;
        });
        policeCoverage.clear();
        if (!(agentInfo.me() instanceof PoliceForce)) return;
        recordMap.forEach((id, record) -> {
            if (!self.equals(id) && worldInfo.getEntity(id) instanceof PoliceForce police
                    && (!police.isHPDefined() || police.getHP() > 0)
                    && (!police.isBuriednessDefined() || police.getBuriedness() == 0)) {
                policeCoverage.addAll(record.getTargetPath());
            }
        });
    }

    @Override
    public void afterCalc(CalcContext context) {
        updateTargetPath(agentInfo.getID(), context.getTargetPath(), agentInfo.getTime(), InfoSource.MY_SELF);
    }

    @Nullable
    public List<EntityID> getTargetPath(@Nonnull EntityID agentId) {
        AgentTargetPathRecord record = recordMap.get(agentId);
        return record == null ? null : record.getTargetPath();
    }

    public int getUpdateTime(@Nonnull EntityID humanId) {
        AgentTargetPathRecord record = recordMap.get(humanId);
        return record == null ? -1 : record.getLastUpdateTime();
    }

    @Nullable
    public InfoSource getInfoSource(@Nonnull EntityID humanId) {
        AgentTargetPathRecord record = recordMap.get(humanId);
        return record == null ? null : record.getInfoSource();
    }

    @Nonnull
    public Set<EntityID> getAreasOnOtherPfCleanPaths() {
        return readOnlyPoliceCoverage;
    }

    private void updateTargetPath(EntityID id, @Nullable List<EntityID> path, int time, InfoSource source) {
        if (!(worldInfo.getEntity(id) instanceof Human)) return;
        AgentTargetPathRecord current = recordMap.get(id);
        if (current != null && time <= current.getLastUpdateTime()) return;
        if (path == null || path.isEmpty()) {
            recordMap.remove(id);
            return;
        }
        AgentTargetPathRecord record = recordMap.computeIfAbsent(id, ignored -> new AgentTargetPathRecord());
        record.setLastUpdateTime(time);
        record.setTargetPath(path);
        record.setInfoSource(source);
    }
}
