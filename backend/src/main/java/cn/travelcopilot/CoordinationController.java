package cn.travelcopilot;

import cn.travelcopilot.CoordinationModels.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 协作入口使用当前会话，不接收组织、角色或业务批准字段。 */
@RestController
@RequestMapping("/api")
public class CoordinationController {
    private final AuthService auth;
    private final CoordinationService service;

    public CoordinationController(AuthService auth, CoordinationService service) {
        this.auth = auth;
        this.service = service;
    }

    @PostMapping("/trips/{tripId}/coordination-runs")
    public View start(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId,
            @Valid @RequestBody StartInput input) {
        return service.start(auth.actor(token), tripId, input);
    }

    @GetMapping("/trips/{tripId}/coordination-runs")
    public List<View> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId) {
        return service.list(auth.actor(token), tripId);
    }

    @GetMapping("/coordination-runs/{id}")
    public View get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.get(auth.actor(token), id);
    }

    @PostMapping("/coordination-runs/{id}/confirm")
    public View confirm(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody RevisionInput input) {
        return service.confirm(auth.actor(token), id, input.revision());
    }

    @PostMapping("/coordination-runs/{id}/cancel")
    public View cancel(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.cancel(auth.actor(token), id);
    }

    @PostMapping("/coordination-runs/{id}/replan")
    public View replan(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody ReplanInput input) {
        return service.reviseCandidates(auth.actor(token), id, input);
    }
}
