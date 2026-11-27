package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/** 本地开发账户认证。令牌仅存摘要，8小时有效；每次请求从数据库获取组织、部门与角色。 */
@Service
public class AuthService implements ApplicationRunner {
    private static final String IDENTITY_SQL =
            "SELECT"
                + " u.id,u.username,u.display_name,u.role,u.password_hash,u.organization_id,o.code,o.name"
                + " AS organization_name,u.department_id,d.name AS department_name FROM app_user u"
                + " JOIN organization o ON o.id=u.organization_id JOIN department d ON"
                + " d.organization_id=u.organization_id AND d.id=u.department_id ";
    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AuthService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed("employee", "林知行", Role.EMPLOYEE, "demo");
        seed("colleague", "陈悦", Role.EMPLOYEE, "demo");
        seed("manager", "周经理", Role.MANAGER, "demo");
        seed("finance", "许会计", Role.FINANCE, "demo");
        seed("admin", "组织管理员", Role.ADMIN, "demo");
        seed("employee_b", "远川员工", Role.EMPLOYEE, "partner");
        seed("manager_b", "远川经理", Role.MANAGER, "partner");
        seed("finance_b", "远川财务", Role.FINANCE, "partner");
        seed("admin_b", "远川管理员", Role.ADMIN, "partner");
        jdbc.update("DELETE FROM auth_session WHERE expires_at < ?", Timestamp.from(Instant.now()));
    }

    private void seed(String username, String name, Role role, String organizationCode) {
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM app_user WHERE username=?", Integer.class, username)
                == 0)
            jdbc.update(
                    "INSERT INTO"
                        + " app_user(id,username,display_name,role,password_hash,organization_id,department_id)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    username,
                    name,
                    role.name(),
                    encoder.encode("Travel@2026"),
                    "org-" + organizationCode,
                    "dept-" + organizationCode);
    }

    /** 组织代码仅用于查找登录账户，业务身份仍从该账户解析；省略代码兼容原演示组织。 */
    public Map<String, Object> login(Login input) {
        String organizationCode =
                input.organizationCode() == null ? "demo" : input.organizationCode();
        var credentials =
                jdbc.query(
                        IDENTITY_SQL + "WHERE u.username=? AND o.code=?",
                        (rs, n) -> new Credential(readActor(rs), rs.getString("password_hash")),
                        input.username(),
                        organizationCode);
        require(
                credentials.size() == 1
                        && encoder.matches(input.password(), credentials.getFirst().passwordHash()),
                401,
                "LOGIN_FAILED",
                "组织、账号或密码不正确");
        Actor actor = credentials.getFirst().actor();
        String token = UUID.randomUUID() + "." + UUID.randomUUID();
        jdbc.update(
                "INSERT INTO auth_session(token_hash,user_id,expires_at) VALUES(?,?,?)",
                hash(token),
                actor.id(),
                Timestamp.from(Instant.now().plusSeconds(28800)));
        return Map.of("token", token, "user", actor);
    }

    /** 会话关联当前账户，前端自行声明的租户头、用户ID和角色不会影响授权。 */
    public Actor actor(String authorization) {
        require(
                authorization != null
                        && authorization.startsWith("Bearer ")
                        && authorization.length() < 200,
                401,
                "UNAUTHENTICATED",
                "请先登录");
        var actors =
                jdbc.query(
                        IDENTITY_SQL
                                + "JOIN auth_session s ON s.user_id=u.id WHERE s.token_hash=? AND"
                                + " s.expires_at>?",
                        (rs, n) -> readActor(rs),
                        hash(authorization.substring(7)),
                        Timestamp.from(Instant.now()));
        require(actors.size() == 1, 401, "UNAUTHENTICATED", "登录已过期，请重新登录");
        return actors.getFirst();
    }

    /** 撤销当前标签页会话，其他已签发会话独立保留。 */
    public void logout(String authorization) {
        actor(authorization);
        jdbc.update(
                "DELETE FROM auth_session WHERE token_hash=?", hash(authorization.substring(7)));
    }

    /** 后台任务按持久化归属重新读取当前角色和组织，不复用过期的请求令牌或角色快照。 */
    Actor taskActor(String organizationId, String ownerId) {
        Actor actor = coordinationActor(organizationId, ownerId);
        TripService.role(actor, Role.EMPLOYEE);
        return actor;
    }

    /** 后台协作重新读取真实身份；具体角色及资源权限由协作服务再次核验。 */
    Actor coordinationActor(String organizationId, String ownerId) {
        var actors =
                jdbc.query(
                        IDENTITY_SQL + "WHERE u.organization_id=? AND u.id=?",
                        (rs, row) -> readActor(rs),
                        organizationId,
                        ownerId);
        require(actors.size() == 1, 403, "TASK_OWNER_UNAVAILABLE", "任务所属员工已不可用");
        return actors.getFirst();
    }

    private Actor readActor(ResultSet rs) throws SQLException {
        return new Actor(
                rs.getString("id"),
                rs.getString("username"),
                rs.getString("display_name"),
                Role.valueOf(rs.getString("role")),
                rs.getString("organization_id"),
                rs.getString("code"),
                rs.getString("organization_name"),
                rs.getString("department_id"),
                rs.getString("department_name"));
    }

    private String hash(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record Credential(Actor actor, String passwordHash) {}
}
