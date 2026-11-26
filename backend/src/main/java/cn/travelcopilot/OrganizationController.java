package cn.travelcopilot;

import org.springframework.web.bind.annotation.*;

/** 基础管理接口；授权和查询范围统一由认证会话决定。 */
@RestController
@RequestMapping("/api/organization")
public class OrganizationController {
    private final AuthService auth;
    private final OrganizationService organizations;

    public OrganizationController(AuthService auth, OrganizationService organizations) {
        this.auth = auth;
        this.organizations = organizations;
    }

    @GetMapping
    public OrganizationService.OrganizationView overview(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(defaultValue = "0") int page) {
        return organizations.overview(auth.actor(token), page);
    }
}
