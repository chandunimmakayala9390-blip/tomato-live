package com.tomato.rider.controller;

import com.tomato.dispatch.dto.OfferActionResponse;
import com.tomato.dispatch.dto.RiderOffersListResponse;
import com.tomato.dispatch.service.DispatchService;
import com.tomato.location.RiderLocationService;
import com.tomato.location.dto.RiderLocationResponse;
import com.tomato.location.dto.UpdateRiderLocationRequest;
import com.tomato.rider.Riders;
import com.tomato.rider.dto.RiderResponse;
import com.tomato.rider.service.RiderService;
import com.tomato.tracking.service.TrackingService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Riders & Dispatch", description = "Rider profile, live location updates, and offer acceptance")
public class RiderController {

    private final RiderService riderService;
    private final RiderLocationService riderLocationService;
    private final DispatchService dispatchService;
    private final TrackingService trackingService;

    public RiderController(
            RiderService riderService,
            RiderLocationService riderLocationService,
            DispatchService dispatchService,
            TrackingService trackingService) {
        this.riderService = riderService;
        this.riderLocationService = riderLocationService;
        this.dispatchService = dispatchService;
        this.trackingService = trackingService;
    }

    @GetMapping("/api/rider/me")
    @Operation(summary = "Get current rider profile")
    public ResponseEntity<RiderResponse> getMyProfile() {
        return ResponseEntity.ok(riderService.getMyProfile());
    }

    @PostMapping("/api/riders/{id}/location")
    @Operation(summary = "Update rider live location in Redis GEO (pings every ~5s)")
    public ResponseEntity<RiderLocationResponse> updateLocation(
            @PathVariable Long id,
            @Valid @RequestBody UpdateRiderLocationRequest request,
            java.security.Principal principal) {

        Riders rider = dispatchService.requireOwnedRider(id);
        RiderLocationResponse response = riderLocationService.updateLocation(
                rider.getId(), request.latitude(), request.longitude(), principal.getName());
        trackingService.publishRiderLocationUpdate(rider.getId());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/api/riders/{id}/offers")
    @Operation(summary = "Retrieve active pending dispatch offers for the authenticated rider")
    public ResponseEntity<RiderOffersListResponse> getOffers(@PathVariable Long id) {
        return ResponseEntity.ok(dispatchService.getPendingOffersForRider(id));
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a pending delivery offer (concurrency-safe, enforces capacity & expiry)")
    public ResponseEntity<OfferActionResponse> acceptOffer(
            @PathVariable Long id,
            @PathVariable Long offerId) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/reject")
    @Operation(summary = "Reject a pending delivery offer and trigger re-dispatch")
    public ResponseEntity<OfferActionResponse> rejectOffer(
            @PathVariable Long id,
            @PathVariable Long offerId) {
        return ResponseEntity.ok(dispatchService.rejectOffer(id, offerId));
    }
}
