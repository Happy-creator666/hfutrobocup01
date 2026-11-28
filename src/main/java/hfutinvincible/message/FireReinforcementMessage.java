package hfutinvincible.message;

import adf.core.component.communication.util.BitStreamReader;
import hfutinvincible.anno.HfutMessage;
import hfutinvincible.anno.MessageField;
import hfutinvincible.anno.MessageFieldType;
import rescuecore2.worldmodel.EntityID;

@HfutMessage
public class FireReinforcementMessage extends BaseMessage {
    @MessageField(type = MessageFieldType.AGENT_ID)
    private EntityID requester;
    @MessageField(type = MessageFieldType.AGENT_ID)
    private EntityID helper;
    @MessageField(type = MessageFieldType.AREA_ID)
    private EntityID area;
    @MessageField(type = MessageFieldType.INTEGER)
    private int victim;
    @MessageField(type = MessageFieldType.INTEGER, bitLength = 13)
    private int work;
    @MessageField(type = MessageFieldType.EXACT_TIME_TO_DEAD)
    private int digBy;
    @MessageField(type = MessageFieldType.BOOLEAN)
    private boolean accepted;

    public FireReinforcementMessage(EntityID requester, EntityID helper, EntityID area,
                                    EntityID victim, int work, int digBy, boolean accepted) {
        super(true);
        this.requester = requester;
        this.helper = helper;
        this.area = area;
        this.victim = victim.getValue();
        this.work = work;
        this.digBy = digBy;
        this.accepted = accepted;
    }

    public FireReinforcementMessage(boolean isRadio, int sender, int ttl, BitStreamReader reader) {
        super(isRadio, sender, ttl, reader);
    }

    public EntityID requester() { return requester; }
    public EntityID helper() { return helper; }
    public EntityID area() { return area; }
    public EntityID victim() { return new EntityID(victim); }
    public int work() { return work; }
    public int digBy() { return digBy; }
    public boolean accepted() { return accepted; }

    public boolean matches(FireReinforcementMessage other) {
        return requester.equals(other.requester) && helper.equals(other.helper)
                && area.equals(other.area) && victim == other.victim;
    }

    public FireReinforcementMessage accept() {
        return new FireReinforcementMessage(requester, helper, area, victim(), work, digBy, true);
    }
}
