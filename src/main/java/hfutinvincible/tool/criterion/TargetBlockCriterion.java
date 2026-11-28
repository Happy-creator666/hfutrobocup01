package hfutinvincible.tool.criterion;

import adf.core.agent.info.WorldInfo;
import hfutinvincible.anno.AgentType;
import hfutinvincible.anno.Autowired;
import hfutinvincible.anno.HfutTool;
import hfutinvincible.tool.LifeCycle;
import hfutinvincible.tool.Params;
import hfutinvincible.tool.human.TargetBlockTool;
import org.jblas.DoubleMatrix;
import rescuecore2.standard.entities.*;
import rescuecore2.worldmodel.EntityID;

import javax.annotation.Nonnull;
import java.util.List;
import java.util.Map;

@HfutTool
@AgentType({PoliceForce.class})
public class TargetBlockCriterion implements LifeCycle, ICriterion<Area> {
    @Autowired WorldInfo worldInfo;
    @Autowired TargetBlockTool targetBlockTool;

    private final Params params = new Params("TargetBlockCriterion");

    @Nonnull
    @Override
    public Map<CriterionEnum, DoubleMatrix> evaluate(@Nonnull List<Area> candidates) {
        double civilianWeight = params.getDouble("cvBlock", 0.5);
        double ambulanceWeight = params.getDouble("atBlock", 1.5);
        double firefighterWeight = params.getDouble("fbBlock", 1.0);
        DoubleMatrix scores = DoubleMatrix.zeros(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            double total = 0;
            for (EntityID id : targetBlockTool.getBlockedAgentIdsBy(candidates.get(i).getID())) {
                StandardEntity entity = worldInfo.getEntity(id);
                if (entity instanceof Civilian) total += civilianWeight;
                else if (entity instanceof AmbulanceTeam) total += ambulanceWeight;
                else if (entity instanceof FireBrigade) total += firefighterWeight;
            }
            scores.put(i, total);
        }
        return Map.of(CriterionEnum.blockTargetPriority, scores);
    }
}
