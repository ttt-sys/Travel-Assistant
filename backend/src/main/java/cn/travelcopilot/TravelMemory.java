package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import jakarta.validation.Validator;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 本人明确确认的结构化偏好；不自动学习聊天，不缓存可删除记忆。 */
@Service
public class TravelMemory {
    /** hotelLimitCents为人民币分/晚，仅作为偏好，不替代制度或申请总预算。 */
    public record Preference(
            int version,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference,
            Long hotelLimitCents) {}

    public record SaveInput(
            @NotNull @Min(0) Integer version,
            @AssertTrue boolean confirmed,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference,
            @Min(100) @Max(1000000) Long hotelLimitCents) {}

    private final JdbcTemplate jdbc;
    private final Validator validator;
    private final TransactionTemplate transaction;

    public TravelMemory(JdbcTemplate jdbc, Validator validator, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.validator = validator;
        this.transaction = transaction;
    }

    /** 仅返回当前员工自己的偏好；未保存时version为0、各偏好为null。 */
    public Preference get(Actor actor) {
        TripService.role(actor, Role.EMPLOYEE);
        var rows =
                jdbc.query(
                        "SELECT version,departure_period,price_preference,hotel_limit_cents FROM"
                                + " travel_preference WHERE organization_id=? AND owner_id=?",
                        (rs, n) ->
                                new Preference(
                                        rs.getInt(1),
                                        rs.getString(2) == null
                                                ? null
                                                : DeparturePeriod.valueOf(rs.getString(2)),
                                        rs.getString(3) == null
                                                ? null
                                                : PricePreference.valueOf(rs.getString(3)),
                                        rs.getObject(4, Long.class)),
                        actor.organizationId(),
                        actor.id());
        return rows.isEmpty() ? new Preference(0, null, null, null) : rows.getFirst();
    }

    /** 锁定用户行串行创建与修改；旧版本409。全null是明确清空，版本仍递增。 */
    public Preference save(Actor actor, SaveInput input) {
        TripService.role(actor, Role.EMPLOYEE);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_MEMORY",
                "请明确确认合法偏好");
        return transaction.execute(
                tx -> {
                    jdbc.queryForObject(
                            "SELECT id FROM app_user WHERE organization_id=? AND id=? FOR UPDATE",
                            String.class,
                            actor.organizationId(),
                            actor.id());
                    Preference previous = get(actor);
                    require(
                            previous.version() == input.version(),
                            409,
                            "STALE_VERSION",
                            "偏好已变化，请刷新后重试");
                    if (previous.version() == 0)
                        jdbc.update(
                                "INSERT INTO travel_preference(organization_id,owner_id,version)"
                                        + " VALUES(?,?,0)",
                                actor.organizationId(),
                                actor.id());
                    jdbc.update(
                            "UPDATE travel_preference SET"
                                + " version=version+1,departure_period=?,price_preference=?,hotel_limit_cents=?"
                                + " WHERE organization_id=? AND owner_id=?",
                            input.departurePeriod() == null ? null : input.departurePeriod().name(),
                            input.pricePreference() == null ? null : input.pricePreference().name(),
                            input.hotelLimitCents(),
                            actor.organizationId(),
                            actor.id());
                    return get(actor);
                });
    }
}
