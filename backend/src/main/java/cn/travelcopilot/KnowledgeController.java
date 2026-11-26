package cn.travelcopilot;

import cn.travelcopilot.KnowledgeModels.*;

import jakarta.validation.Valid;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 制度 HTTP 边界；身份来自会话，内容始终作为纯文本响应，不接受外部 URL 导入。 */
@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {
    private final AuthService auth;
    private final KnowledgeService knowledge;
    private final TripService trips;
    private final PolicyRules rules;

    public KnowledgeController(
            AuthService auth, KnowledgeService knowledge, TripService trips, PolicyRules rules) {
        this.auth = auth;
        this.knowledge = knowledge;
        this.trips = trips;
        this.rules = rules;
    }

    @GetMapping("/documents")
    public List<Document> list(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return knowledge.list(auth.actor(token));
    }

    @GetMapping("/documents/{id}")
    public Detail detail(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return knowledge.detail(auth.actor(token), id);
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Detail upload(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestPart("metadata") UploadInput input,
            @RequestPart("file") MultipartFile file) {
        return knowledge.upload(auth.actor(token), null, input, file);
    }

    @PostMapping(value = "/documents/{id}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Detail version(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestPart("metadata") UploadInput input,
            @RequestPart("file") MultipartFile file) {
        return knowledge.upload(auth.actor(token), id, input, file);
    }

    @PostMapping("/documents/{id}/publish")
    public Document publish(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody PublishInput input) {
        return knowledge.publish(auth.actor(token), id, input);
    }

    @PostMapping("/documents/{id}/withdraw")
    public Document withdraw(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody Models.VersionInput input) {
        return knowledge.withdraw(auth.actor(token), id, input.version());
    }

    @GetMapping("/documents/{id}/audit")
    public List<Audit> audit(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return knowledge.audit(auth.actor(token), id);
    }

    @GetMapping("/documents/{id}/versions/{version}/file")
    public ResponseEntity<byte[]> file(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @PathVariable int version) {
        Download download = knowledge.download(auth.actor(token), id, version);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(
                        "Content-Disposition",
                        ContentDisposition.attachment()
                                .filename(download.fileName(), StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox")
                .body(download.bytes());
    }

    @PostMapping("/questions")
    public Answer ask(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody QuestionInput input) {
        return knowledge.ask(auth.actor(token), input);
    }

    @GetMapping("/questions/{id}")
    public Answer answer(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return knowledge.answer(auth.actor(token), id);
    }

    @GetMapping("/trips/{id}/check")
    public Map<String, Object> check(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        var actor = auth.actor(token);
        var trip = trips.get(actor, id);
        boolean locked = trip.approvedPlan != null;
        var saved = rules.saved(trip);
        if (locked)
            return Map.of(
                    "locked",
                    true,
                    "evaluations",
                    saved == null
                            ? List.of()
                            : List.of(
                                    Map.of("planId", trip.approvedPlan.id(), "evaluation", saved)));
        return Map.of(
                "locked",
                false,
                "evaluations",
                trip.plans.stream()
                        .map(
                                plan ->
                                        Map.of(
                                                "planId",
                                                plan.id(),
                                                "evaluation",
                                                rules.evaluate(actor, trip, plan)))
                        .toList());
    }
}
