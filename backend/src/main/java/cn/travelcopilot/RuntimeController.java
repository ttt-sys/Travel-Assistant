package cn.travelcopilot;

import cn.travelcopilot.RuntimeModels.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

/** 运行配置与审计只开放给当前组织管理员；不接收组织或调用者身份参数。 */
@RestController
@RequestMapping("/api/runtime")
public class RuntimeController {
    private final AuthService auth;
    private final RuntimeGovernance governance;
    private final ModelBudget budget;

    public RuntimeController(AuthService auth, RuntimeGovernance governance, ModelBudget budget) {
        this.auth = auth;
        this.governance = governance;
        this.budget = budget;
    }

    @GetMapping
    public Overview overview(
            @RequestHeader(value = "Authorization", required = false) String token) {
        var actor = auth.actor(token);
        TripService.role(actor, cn.travelcopilot.Models.Role.ADMIN);
        return new Overview(
                governance.current(actor),
                governance.history(actor),
                governance.admissions(actor),
                budget.calls(actor),
                budget.budget(actor));
    }

    @PutMapping
    public Revision update(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody Update input) {
        return governance.update(auth.actor(token), input);
    }

    @PostMapping("/rollback")
    public Revision rollback(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody Rollback input) {
        return governance.rollback(auth.actor(token), input);
    }
}
