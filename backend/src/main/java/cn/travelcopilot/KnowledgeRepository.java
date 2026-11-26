package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.KnowledgeModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.*;

/** 组织内制度存储。调用方持有事务；权限过滤先于加载原文、向量、规则及答案。 */
@Repository
public class KnowledgeRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public KnowledgeRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 发布、撤回、检索和硬规则校验共用组织行锁，避免版本切换时读到不一致的索引。 */
    public void lock(String organizationId) {
        jdbc.queryForObject(
                "SELECT id FROM organization WHERE id=? FOR UPDATE", String.class, organizationId);
    }

    public List<Document> documents(Actor actor) {
        return jdbc.query(
                "SELECT id,title,department_id,revision,latest_version,published_version FROM"
                    + " policy_document WHERE organization_id=? AND (?='ADMIN' OR department_id IS"
                    + " NULL OR department_id=?) AND (?='ADMIN' OR published_version IS NOT NULL)"
                    + " ORDER BY title,id LIMIT 50",
                this::readDocument,
                actor.organizationId(),
                actor.role().name(),
                actor.departmentId(),
                actor.role().name());
    }

    /** 不可见和不存在均为 404；普通用户不能访问草稿及撤回文档。 */
    public Document document(Actor actor, String id) {
        return documents(actor).stream()
                .filter(d -> d.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND", "制度不存在或不可见"));
    }

    public List<Version> versions(Actor actor, Document document) {
        return jdbc.query(
                "SELECT"
                    + " version_no,file_name,content_hash,effective_from,effective_to,rules_json,chunk_count,created_at_ms"
                    + " FROM policy_version WHERE organization_id=? AND document_id=? AND"
                    + " (?='ADMIN' OR version_no=?) ORDER BY version_no DESC",
                (rs, n) ->
                        new Version(
                                rs.getInt(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getDate(4).toLocalDate(),
                                rs.getDate(5).toLocalDate(),
                                decode(rs.getString(6), Rules.class),
                                rs.getInt(7),
                                rs.getLong(8)),
                actor.organizationId(),
                document.id(),
                actor.role().name(),
                document.publishedVersion());
    }

    public Version version(Actor actor, Document document, int version) {
        return versions(actor, document).stream()
                .filter(v -> v.version() == version)
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND", "制度版本不存在或不可见"));
    }

    public byte[] original(Actor actor, Document document, Version version) {
        return Base64.getDecoder()
                .decode(
                        jdbc.queryForObject(
                                "SELECT original_base64 FROM policy_version WHERE organization_id=?"
                                        + " AND document_id=? AND version_no=?",
                                String.class,
                                actor.organizationId(),
                                document.id(),
                                version.version()));
    }

    /** 原始数据只在当前允许的发布版本、适用部门和有效日期内参与检索，包括管理员提问。 */
    public List<Source> active(Actor actor, LocalDate asOf) {
        List<Source> sources = new ArrayList<>();
        for (Document document : documents(actor)) {
            if (document.publishedVersion() == null
                    || (document.departmentId() != null
                            && !document.departmentId().equals(actor.departmentId()))) continue;
            Version version = version(actor, document, document.publishedVersion());
            if (asOf.isBefore(version.effectiveFrom()) || asOf.isAfter(version.effectiveTo()))
                continue;
            List<Chunk> chunks =
                    jdbc.query(
                            "SELECT paragraph_no,content,vector_json FROM policy_chunk WHERE"
                                + " organization_id=? AND document_id=? AND version_no=? ORDER BY"
                                + " paragraph_no",
                            (rs, n) ->
                                    new Chunk(
                                            document.id(),
                                            version.version(),
                                            rs.getInt(1),
                                            rs.getString(2),
                                            decode(rs.getString(3), double[].class)),
                            actor.organizationId(),
                            document.id(),
                            version.version());
            sources.add(new Source(document, version, chunks));
        }
        return sources;
    }

    public void insertDocument(Actor actor, Document document) {
        require(
                jdbc.queryForObject(
                                "SELECT COUNT(*) FROM policy_document WHERE organization_id=?",
                                Integer.class,
                                actor.organizationId())
                        < 50,
                409,
                "POLICY_LIMIT",
                "每个组织最多 50 份制度");
        if (document.departmentId() != null)
            require(
                    jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM department WHERE organization_id=? AND"
                                            + " id=?",
                                    Integer.class,
                                    actor.organizationId(),
                                    document.departmentId())
                            == 1,
                    400,
                    "POLICY_SCOPE",
                    "适用部门不属于当前组织");
        jdbc.update(
                "INSERT INTO"
                    + " policy_document(id,organization_id,title,department_id,revision,latest_version,published_version)"
                    + " VALUES(?,?,?,?,0,0,NULL)",
                document.id(),
                actor.organizationId(),
                document.title(),
                document.departmentId());
    }

    /** 文档元信息、原字节、规则、所有分段和向量在同一事务中写入，成功才算索引就绪。 */
    public void insertVersion(
            Actor actor, Document document, Version version, byte[] bytes, List<String> chunks) {
        jdbc.update(
                "INSERT INTO"
                    + " policy_version(organization_id,document_id,version_no,file_name,original_base64,content_hash,effective_from,effective_to,rules_json,chunk_count,created_at_ms)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                actor.organizationId(),
                document.id(),
                version.version(),
                version.fileName(),
                Base64.getEncoder().encodeToString(bytes),
                version.contentHash(),
                version.effectiveFrom(),
                version.effectiveTo(),
                encode(version.rules()),
                chunks.size(),
                version.createdAtMs());
        for (int i = 0; i < chunks.size(); i++)
            jdbc.update(
                    "INSERT INTO"
                        + " policy_chunk(organization_id,document_id,version_no,paragraph_no,content,vector_json)"
                        + " VALUES(?,?,?,?,?,?)",
                    actor.organizationId(),
                    document.id(),
                    version.version(),
                    i + 1,
                    chunks.get(i),
                    encode(KnowledgeIndex.vector(chunks.get(i))));
        update(actor, document, version.version(), document.publishedVersion());
        audit(actor, document.id(), "INDEXED", version.version());
    }

    public void update(Actor actor, Document document, int latest, Integer published) {
        require(
                jdbc.update(
                                "UPDATE policy_document SET"
                                    + " revision=revision+1,latest_version=?,published_version=?"
                                    + " WHERE organization_id=? AND id=? AND revision=?",
                                latest,
                                published,
                                actor.organizationId(),
                                document.id(),
                                document.revision())
                        == 1,
                409,
                "STALE_VERSION",
                "制度已更新，请刷新");
    }

    public void audit(Actor actor, String id, String action, int version) {
        jdbc.update(
                "INSERT INTO"
                    + " policy_audit(id,organization_id,document_id,actor_id,action,version_no,at_ms)"
                    + " VALUES(?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                actor.organizationId(),
                id,
                actor.id(),
                action,
                version,
                System.currentTimeMillis());
    }

    public List<Audit> audit(Actor actor, String id) {
        return jdbc.query(
                "SELECT actor_id,action,version_no,at_ms FROM policy_audit WHERE organization_id=?"
                        + " AND document_id=? ORDER BY at_ms DESC,id DESC LIMIT 100",
                (rs, n) -> new Audit(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4)),
                actor.organizationId(),
                id);
    }

    public void saveAnswer(Actor actor, Answer answer) {
        jdbc.update(
                "INSERT INTO policy_answer(id,organization_id,owner_id,snapshot_json,created_at_ms)"
                        + " VALUES(?,?,?,?,?)",
                answer.id(),
                actor.organizationId(),
                actor.id(),
                encode(answer),
                answer.createdAtMs());
    }

    public Answer answer(Actor actor, String id) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM policy_answer WHERE organization_id=? AND"
                                + " owner_id=? AND id=?",
                        (rs, n) -> decode(rs.getString(1), Answer.class),
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(rows.size() == 1, 404, "NOT_FOUND", "问答记录不存在或不可见");
        return rows.getFirst();
    }

    /** 随提交审批事务保存当时依据，历史引用不是当前可下载文档的授权凭据。 */
    public void saveEvaluation(Trip trip, Evaluation evaluation) {
        jdbc.update(
                "DELETE FROM travel_policy_snapshot WHERE organization_id=? AND trip_id=? AND"
                        + " plan_revision=?",
                trip.organizationId,
                trip.id,
                trip.planRevision);
        jdbc.update(
                "INSERT INTO"
                    + " travel_policy_snapshot(organization_id,trip_id,plan_revision,evaluation_json)"
                    + " VALUES(?,?,?,?)",
                trip.organizationId,
                trip.id,
                trip.planRevision,
                encode(evaluation));
    }

    public Evaluation savedEvaluation(Trip trip) {
        var rows =
                jdbc.query(
                        "SELECT evaluation_json FROM travel_policy_snapshot WHERE organization_id=?"
                                + " AND trip_id=? AND plan_revision=?",
                        (rs, n) -> decode(rs.getString(1), Evaluation.class),
                        trip.organizationId,
                        trip.id,
                        trip.planRevision);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Document readDocument(ResultSet rs, int row) throws SQLException {
        return new Document(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getInt(4),
                rs.getInt(5),
                (Integer) rs.getObject(6));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize policy snapshot", ex);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Invalid policy snapshot", ex);
        }
    }
}
