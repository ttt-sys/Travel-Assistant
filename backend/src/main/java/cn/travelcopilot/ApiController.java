package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** HTTP 边界负责参数校验和可信身份解析；详细接口契约见 docs/API.md。 */
@RestController
@RequestMapping("/api")
public class ApiController {
    private final AuthService auth;
    private final TripService trips;
    private final BookingService bookings;
    private final ExpenseService expenses;
    private final ItineraryPlanner planner;

    public ApiController(
            AuthService auth,
            TripService trips,
            BookingService bookings,
            ExpenseService expenses,
            ItineraryPlanner planner) {
        this.auth = auth;
        this.trips = trips;
        this.bookings = bookings;
        this.expenses = expenses;
        this.planner = planner;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@Valid @RequestBody Login input) {
        return auth.login(input);
    }

    @GetMapping("/auth/me")
    public Actor me(@RequestHeader(value = "Authorization", required = false) String token) {
        return auth.actor(token);
    }

    @PostMapping("/auth/logout")
    public Map<String, Boolean> logout(
            @RequestHeader(value = "Authorization", required = false) String token) {
        auth.logout(token);
        return Map.of("success", true);
    }

    @GetMapping("/config")
    public Map<String, Object> config(
            @RequestHeader(value = "Authorization", required = false) String token) {
        auth.actor(token);
        return Map.of(
                "aiMode",
                planner.mode(),
                "cities",
                ItineraryPlanner.CITIES.stream().sorted().toList(),
                "hotelLimitCents",
                40000,
                "supplierMode",
                "SIMULATED");
    }

    @GetMapping("/trips")
    public List<Trip> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(defaultValue = "0") int page) {
        return trips.list(auth.actor(token), page);
    }

    @PostMapping("/trips")
    @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public Trip create(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody TripInput input) {
        return trips.create(auth.actor(token), input);
    }

    @GetMapping("/trips/{id}")
    public Trip get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return trips.get(auth.actor(token), id);
    }

    @PutMapping("/trips/{id}")
    public Trip edit(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @RequestParam int version,
            @Valid @RequestBody TripInput input) {
        return trips.edit(auth.actor(token), id, version, input);
    }

    @PostMapping("/trips/{id}/plan")
    public Trip plan(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody VersionInput input) {
        return trips.plan(auth.actor(token), id, input.version());
    }

    @PostMapping("/trips/{id}/select")
    public Trip select(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody Selection input) {
        return trips.select(auth.actor(token), id, input);
    }

    @PostMapping("/trips/{id}/submit")
    public Trip submit(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody VersionInput input) {
        return trips.submit(auth.actor(token), id, input.version());
    }

    @PostMapping("/trips/{id}/approval")
    public Trip approve(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody Decision input) {
        return trips.approve(auth.actor(token), id, input);
    }

    @PostMapping("/trips/{id}/booking")
    public Trip book(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody BookingInput input) {
        return bookings.book(auth.actor(token), id, input);
    }

    @PostMapping("/trips/{id}/booking/reconcile")
    public Trip reconcile(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return bookings.reconcile(auth.actor(token), id);
    }

    @PostMapping("/trips/{id}/expense")
    public Trip expense(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody ExpenseInput input) {
        return expenses.submit(auth.actor(token), id, input);
    }

    @PostMapping("/trips/{id}/expense/review")
    public Trip review(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody Decision input) {
        return expenses.review(auth.actor(token), id, input);
    }
}
