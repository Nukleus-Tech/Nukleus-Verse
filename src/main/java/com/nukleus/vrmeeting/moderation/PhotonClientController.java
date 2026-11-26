package com.nukleus.vrmeeting.moderation;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name="nukleus.photon.enabled", havingValue="true")
public class PhotonClientController {
    private final PhotonIdentityService service;
    PhotonClientController(PhotonIdentityService service) { this.service=service; }

    record TicketRequest(String channel) {}

    @PostMapping("/api/meeting/{meetingId}/photon/tickets")
    public ResponseEntity<?> ticket(@PathVariable UUID meetingId,@RequestBody TicketRequest body,
                                    @RequestHeader("Authorization") String bearer) {
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).varyBy("Authorization")
            .body(service.ticket(meetingId,body.channel(),bearer));
    }

    @GetMapping("/api/meeting/{meetingId}/photon/bindings")
    public ResponseEntity<?> bindings(@PathVariable UUID meetingId,@RequestHeader("Authorization") String bearer) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Authorization")
            .body(Map.of("bindings",service.roster(meetingId,bearer)));
    }

    @PostMapping("/api/session/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader("Authorization") String bearer) { service.logout(bearer); }
}

