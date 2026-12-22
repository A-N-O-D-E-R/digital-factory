package com.anode.factory.fleet;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@PreAuthorize("hasRole('ADMIN')")
class FleetController {

    record CapacityRequest(@NotNull @Min(0) Integer desired) {}

    private final FleetService fleets;

    FleetController(FleetService fleets) {
        this.fleets = fleets;
    }

    @GetMapping("/fleets")
    List<FleetService.FleetView> all() {
        return fleets.list();
    }

    @PutMapping("/fleets/{fleet}/capacity")
    FleetService.FleetView capacity(@PathVariable String fleet, @Valid @RequestBody CapacityRequest request,
                                    Authentication admin) {
        return fleets.scale(fleet, request.desired(), admin.getName());
    }

    /** Drained now; its instance is stopped once it is idle. */
    @PostMapping("/workers/{id}/retire")
    Map<String, Object> retire(@PathVariable UUID id) {
        var worker = fleets.retire(id);
        return Map.of("id", worker.id(), "retiring", worker.retiring());
    }
}
