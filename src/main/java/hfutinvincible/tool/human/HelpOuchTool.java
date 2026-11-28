package hfutinvincible.tool.human;

import adf.core.agent.communication.MessageManager;
import adf.core.agent.info.AgentInfo;
import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.After;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.misc.OptionsTool;
import rescuecore2.standard.entities.*;
import rescuecore2.standard.messages.AKSpeak;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@HfutTool
@AgentType({AmbulanceTeam.class, PoliceForce.class, FireBrigade.class})
public class HelpOuchTool implements LifeCycle {
    private static final int CALL_MEMORY_ROUNDS = 8;
    private record Listener(int x, int y) {}
    private record Sample(Set<EntityID> areas, Map<EntityID, Integer> callers) {}
    @Autowired AgentInfo agentInfo;
    @Autowired WorldInfo worldInfo;
    @Autowired HumanPositionTool humanPositionTool;
    private final Map<Listener, Sample> samples = new HashMap<>();
    private final Map<EntityID, Integer> hints = new HashMap<>();

    @Override
    @After({"HumanPositionTool"})
    public void updateInfo(MessageManager messageManager) {
        int time = agentInfo.getTime();
        Listener listener = new Listener((int) agentInfo.getX(), (int) agentInfo.getY());
        for (var command : agentInfo.getHeard()) {
            if (!(command instanceof AKSpeak speak) || speak.getChannel() != 0) continue;
            byte[] bytes = speak.getContent();
            if (bytes.length != 4) continue;
            String content = new String(bytes, StandardCharsets.UTF_8);
            if (!"Help".equalsIgnoreCase(content) && !"Ouch".equalsIgnoreCase(content)) continue;
            EntityID caller = speak.getAgentID();
            StandardEntity known = worldInfo.getEntity(caller);
            if (known != null && !(known instanceof Civilian)) continue;
            samples.computeIfAbsent(listener, this::sampleAt).callers().put(caller, time);
        }

        hints.clear();
        samples.values().removeIf(sample -> {
            sample.callers().entrySet().removeIf(call -> time - call.getValue() >= CALL_MEMORY_ROUNDS
                    || (humanPositionTool.getPosition(call.getKey()) != null
                    && humanPositionTool.getUpdateTime(call.getKey()) >= call.getValue() - 1));
            if (sample.callers().isEmpty()) return true;

            // Count distinct listening positions. Repeated calls at one position refresh its evidence.
            for (EntityID area : sample.areas()) {
                int lastVisit = humanPositionTool.getLastVisitTime(area);
                int supported = 0;
                for (int heardAt : sample.callers().values()) {
                    if (lastVisit < heardAt) supported++;
                }
                if (supported > 0) hints.merge(area, supported, Integer::sum);
            }
            return false;
        });
    }

    private Sample sampleAt(Listener listener) {
        int range = OptionsTool.HEARING_RANGE;
        Set<EntityID> areas = worldInfo.getObjectsInRange(listener.x(), listener.y(), range).stream()
                .filter(Area.class::isInstance)
                .map(Area.class::cast)
                .filter(area -> Math.hypot((double) area.getX() - listener.x(), (double) area.getY() - listener.y()) <= range)
                .map(Area::getID)
                .collect(Collectors.toSet());
        return new Sample(areas, new HashMap<>());
    }

    public int getHelpOuchCount(@Nonnull EntityID areaId) {
        return hints.getOrDefault(areaId, 0);
    }
}
