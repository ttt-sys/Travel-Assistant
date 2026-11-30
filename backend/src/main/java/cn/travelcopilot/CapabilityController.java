package cn.travelcopilot;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

/** 能力治理入口；身份沿用服务端Bearer会话，不接收组织ID、用户ID、端点或密钥。 */
@RestController
@RequestMapping("/api")
public class CapabilityController {
    private final AuthService auth;
    private final CapabilityService service;
    private final CapabilityGovernance governance;

    public CapabilityController(
            AuthService auth, CapabilityService service, CapabilityGovernance governance) {
        this.auth = auth;
        this.service = service;
        this.governance = governance;
    }

    @GetMapping("/capabilities")
    public CapabilityService.Overview overview(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return service.overview(auth.actor(token));
    }

    @PutMapping("/capabilities/{id}")
    public CapabilityGovernance.Setting update(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody CapabilityGovernance.SettingInput input) {
        return governance.update(auth.actor(token), id, input);
    }

    @GetMapping("/skills/{id}/context")
    public SkillCatalog.LoadedSkill context(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.load(auth.actor(token), id);
    }

    @PostMapping("/capabilities/mcp/{namespace}/probe")
    public JsonNode probe(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String namespace) {
        return service.probe(auth.actor(token), namespace);
    }

    @PostMapping("/trips/{tripId}/skills/{id}/call")
    public JsonNode call(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId,
            @PathVariable String id,
            @Valid @RequestBody CapabilityService.CallInput input) {
        return service.execute(auth.actor(token), tripId, id, input);
    }
}
