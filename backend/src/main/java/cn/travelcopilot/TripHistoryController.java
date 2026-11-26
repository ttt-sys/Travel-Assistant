package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 历史接口复用申请资源范围，不允许凭审计ID或方案ID跨组织访问。 */
@RestController
@RequestMapping("/api/trips/{id}")
public class TripHistoryController {
    private final AuthService auth;
    private final TripRepository trips;

    public TripHistoryController(AuthService auth, TripRepository trips) {
        this.auth = auth;
        this.trips = trips;
    }

    @GetMapping("/audit")
    public List<Event> audit(
            @PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String token) {
        return trips.get(id, auth.actor(token), false).events;
    }

    @GetMapping("/plans/history")
    public List<PlanRevision> plans(
            @PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String token) {
        return trips.planHistory(id, auth.actor(token));
    }
}
