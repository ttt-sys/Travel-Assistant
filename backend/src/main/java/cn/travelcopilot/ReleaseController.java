package cn.travelcopilot;

import cn.travelcopilot.ReleaseModels.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

/** 本组织管理员发布内容与观测入口；所有服务方法再次核验角色和组织范围。 */
@RestController
@RequestMapping("/api/runtime")
public class ReleaseController {
    private final AuthService auth;
    private final ReleaseService releases;
    private final RuntimeMetrics metrics;

    public ReleaseController(AuthService auth, ReleaseService releases, RuntimeMetrics metrics) {
        this.auth = auth;
        this.releases = releases;
        this.metrics = metrics;
    }

    @GetMapping("/releases")
    public Overview overview(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return releases.overview(auth.actor(token));
    }

    @GetMapping("/releases/{revision}")
    public Snapshot detail(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable int revision) {
        return releases.release(auth.actor(token), revision);
    }

    @GetMapping("/manifests/{hash}")
    public Snapshot manifest(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String hash) {
        return releases.manifest(auth.actor(token), hash);
    }

    @PostMapping("/releases")
    public Revision publish(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody Publish input) {
        return releases.publish(auth.actor(token), input);
    }

    @PostMapping("/releases/rollback")
    public Revision rollback(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody Rollback input) {
        return releases.rollback(auth.actor(token), input);
    }

    @GetMapping("/metrics")
    public RuntimeMetrics.Overview metrics(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return metrics.overview(auth.actor(token));
    }
}
