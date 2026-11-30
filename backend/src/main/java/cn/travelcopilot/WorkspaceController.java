package cn.travelcopilot;

import cn.travelcopilot.Models.Trip;
import cn.travelcopilot.WorkspaceModels.*;

import org.springframework.web.bind.annotation.*;

/** 工作台分页入口；身份只从认证令牌解析，具体查询契约见docs/WORKSPACE_API.md。 */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {
    private final AuthService auth;
    private final TripRepository trips;
    private final WorkspaceRepository workspace;

    public WorkspaceController(
            AuthService auth, TripRepository trips, WorkspaceRepository workspace) {
        this.auth = auth;
        this.trips = trips;
        this.workspace = workspace;
    }

    @GetMapping("/trips")
    public Page<Trip> trips(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "ALL") String state,
            @RequestParam(defaultValue = "") String query) {
        return trips.search(auth.actor(token), page, state, query);
    }

    @GetMapping("/tasks")
    public Tasks tasks(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "ALL") String state,
            @RequestParam(defaultValue = "") String query) {
        return workspace.tasks(auth.actor(token), page, state, query);
    }
}
