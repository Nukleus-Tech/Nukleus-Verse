package com.nukleus.vrmeeting.moderation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "nukleus.moderation.enabled", havingValue = "true")
public class ParticipantModerationController {
    private final ModerationService service;
    public ParticipantModerationController(ModerationService service) { this.service = service; }

    record Submission(@NotNull UUID meetingId, @NotNull @Positive Long targetUserId,
                      @NotBlank @Size(max = 100) String reason, @Size(max = 1000) String comment) {}
    record BlockList(List<Long> blockedUserIds) {}
    record VoiceList(List<Long> allowedUserIds) {}
    record ParticipantList(List<ModerationService.Participant> participants) {}

    @PostMapping("/reports")
    @ResponseStatus(HttpStatus.CREATED)
    public ModerationService.Receipt report(@Valid @RequestBody Submission body) {
        return service.report(body.meetingId().toString(), body.targetUserId(), body.reason(), body.comment());
    }

    @PutMapping("/me/blocked-users/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void block(@PathVariable long userId) { service.setBlocked(userId, true); }

    @DeleteMapping("/me/blocked-users/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unblock(@PathVariable long userId) { service.setBlocked(userId, false); }

    @GetMapping("/me/blocked-users")
    public ResponseEntity<BlockList> blocks() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Authorization")
            .body(new BlockList(service.blockedUsers()));
    }

    @GetMapping("/api/meeting/{meetingId}/participants")
    public ResponseEntity<ParticipantList> participants(@PathVariable UUID meetingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Authorization")
            .body(new ParticipantList(service.participants(meetingId.toString())));
    }

    @GetMapping("/api/meeting/{meetingId}/voice-permissions")
    public ResponseEntity<VoiceList> voice(@PathVariable UUID meetingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Authorization")
            .body(new VoiceList(service.voicePermissions(meetingId.toString())));
    }
}
