package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 将用户确认的偏好应用到草稿，锁序用户→会话，与偏好清空串行。 */
@Service
public class MemoryApplication {
    private final TravelMemory memory;
    private final ConversationService conversations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public MemoryApplication(
            TravelMemory memory,
            ConversationService conversations,
            JdbcTemplate jdbc,
            TransactionTemplate transaction) {
        this.memory = memory;
        this.conversations = conversations;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** 只应用最新已保存偏好；空记忆409、旧草稿409，日期/预算/授权字段不变。 */
    public Conversation apply(Actor actor, String id, int version) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    jdbc.queryForObject(
                            "SELECT id FROM app_user WHERE organization_id=? AND id=? FOR UPDATE",
                            String.class,
                            actor.organizationId(),
                            actor.id());
                    var preference = memory.get(actor);
                    BusinessException.require(
                            preference.departurePeriod() != null
                                    || preference.pricePreference() != null
                                    || preference.hotelLimitCents() != null,
                            409,
                            "MEMORY_EMPTY",
                            "没有可应用的偏好");
                    Draft draft = conversations.get(actor, id).draft();
                    String notes = draft.preferences();
                    if (preference.hotelLimitCents() != null)
                        notes =
                                "酒店意向价格每晚不超过"
                                        + java.math.BigDecimal.valueOf(
                                                        preference.hotelLimitCents(), 2)
                                                .toPlainString()
                                        + "元（最终以制度校验为准）";
                    return conversations.edit(
                            actor,
                            id,
                            new DraftInput(
                                    version,
                                    new Draft(
                                            draft.origin(),
                                            draft.destination(),
                                            draft.startDate(),
                                            draft.endDate(),
                                            draft.purpose(),
                                            draft.budgetCents(),
                                            notes,
                                            draft.meetingLocation(),
                                            preference.departurePeriod() == null
                                                    ? draft.departurePeriod()
                                                    : preference.departurePeriod(),
                                            preference.pricePreference() == null
                                                    ? draft.pricePreference()
                                                    : preference.pricePreference())));
                });
    }
}
