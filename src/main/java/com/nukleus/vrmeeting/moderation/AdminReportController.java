package com.nukleus.vrmeeting.moderation;

import com.nukleus.vrmeeting.security.JwtUtil;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/admin/reports")
@CrossOrigin(origins = "${nukleus.moderation.admin.origin:https://admin.invalid}")
@ConditionalOnProperty(name = "nukleus.moderation.enabled", havingValue = "true")
public class AdminReportController {
    private final ModerationService service;
    private final JwtUtil adminTokens;
    public AdminReportController(ModerationService service, JwtUtil adminTokens) {
        this.service = service;
        this.adminTokens = adminTokens;
    }
    record Review(String status) {}

    @GetMapping
    public List<ModerationService.Report> queue(Authentication moderator,
            @RequestParam(defaultValue = "9223372036854775807") long beforeId,
            @RequestParam(defaultValue = "50") int limit) {
        requireAdmin(moderator);
        return service.reports(beforeId, limit);
    }

    @PatchMapping("/{reportId}")
    public ModerationService.Receipt review(Authentication moderator, @PathVariable long reportId,
                                            @RequestBody Review decision) {
        requireAdmin(moderator);
        return service.review(reportId, decision.status(), moderator.getName());
    }

    private void requireAdmin(Authentication moderator) {
        if (moderator == null || !moderator.isAuthenticated() ||
            moderator.getAuthorities().stream().noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            throw ModerationService.error(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED");
        }
        if (!adminTokens.hasExternalSigningKey())
            throw ModerationService.error(HttpStatus.SERVICE_UNAVAILABLE, "ADMIN_SIGNING_KEY_REQUIRED");
    }
}
