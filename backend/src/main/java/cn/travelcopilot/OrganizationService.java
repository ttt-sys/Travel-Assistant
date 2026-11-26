package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/** 组织基础管理的只读入口；不提供隐式跨组织管理或通过管理员审批差旅的能力。 */
@Service
public class OrganizationService {
    private final JdbcTemplate jdbc;

    public OrganizationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 管理员分页查看本组织成员与部门，不返回密码摘要或会话。页码0起，每页50条。 */
    public OrganizationView overview(Actor actor, int page) {
        TripService.role(actor, Role.ADMIN);
        BusinessException.require(page >= 0 && page <= 1000, 400, "INVALID_PAGE", "页码范围为0–1000");
        var departments =
                jdbc.query(
                        "SELECT id,name FROM department WHERE organization_id=? ORDER BY name LIMIT"
                                + " 200",
                        (rs, n) -> new DepartmentView(rs.getString(1), rs.getString(2)),
                        actor.organizationId());
        var members =
                jdbc.query(
                        "SELECT u.id,u.username,u.display_name,u.role,d.name FROM app_user u JOIN"
                            + " department d ON d.organization_id=u.organization_id AND"
                            + " d.id=u.department_id WHERE u.organization_id=? ORDER BY u.username"
                            + " LIMIT 50 OFFSET ?",
                        (rs, n) ->
                                new MemberView(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        Role.valueOf(rs.getString(4)),
                                        rs.getString(5)),
                        actor.organizationId(),
                        page * 50);
        long total =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM app_user WHERE organization_id=?",
                        Long.class,
                        actor.organizationId());
        return new OrganizationView(
                actor.organizationCode(),
                actor.organizationName(),
                departments,
                members,
                total,
                page);
    }

    public record DepartmentView(String id, String name) {}

    public record MemberView(
            String id, String username, String name, Role role, String departmentName) {}

    public record OrganizationView(
            String code,
            String name,
            List<DepartmentView> departments,
            List<MemberView> members,
            long total,
            int page) {}
}
