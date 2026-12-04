package com.nukleus.vrmeeting.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/photon")
@ConditionalOnProperty(name="nukleus.photon.enabled", havingValue="true")
public class PhotonCallbackController {
    private static final Logger log = LoggerFactory.getLogger(PhotonCallbackController.class);
    private final PhotonIdentityService service;
    private final PhotonSettings settings;
    PhotonCallbackController(PhotonIdentityService service, PhotonSettings settings) {
        this.service=service; this.settings=settings;
    }

    private static ResponseEntity<?> reply(int status,Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping({"/{channel:fusion|voice}/auth"})
    public ResponseEntity<?> auth(@PathVariable String channel,@RequestBody JsonNode body) {
        var admission=service.redeem(channel,body.path("ticket").textValue());
        if (admission.isEmpty()) return reply(200, Map.of("ResultCode",2,"Message","Denied"));
        var grant=admission.get();
        return reply(200,Map.of("ResultCode",1,"UserId",grant.id().toString(),
            "AuthCookie",Map.of("proof",grant.proof())));
    }

    private boolean provider(String secret,JsonNode body,boolean fusion) {
        String expected=fusion ? settings.fusionSecret : settings.voiceSecret;
        return secret!=null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8)) &&
            (fusion ? settings.fusionApp : settings.voiceApp).toString().equalsIgnoreCase(body.path("AppId").asText());
    }
    private static UUID id(JsonNode body) {
        String value=body.path("UserId").asText();
        try {
            UUID parsed=UUID.fromString(value);
            return parsed.toString().equals(value) ? parsed : null;
        } catch (IllegalArgumentException e) { return null; }
    }
    private boolean deployment(JsonNode b, String expectedWireVersion) {
        return expectedWireVersion.equals(b.path("AppVersion").textValue())
            && settings.region.equalsIgnoreCase(b.path("Region").textValue());
    }
    private static ResponseEntity<?> result(boolean accepted,boolean fusion) {
        return reply(!accepted && fusion ? 400 : 200, accepted ? Map.of("ResultCode",0)
                : Map.of("ResultCode",1,"Message","Denied"));
    }

    private boolean safeProbeVersion(JsonNode body) {
        String version = body.path("AppVersion").textValue();
        return settings.region.equalsIgnoreCase(body.path("Region").textValue())
                && version != null && version.matches("[A-Za-z0-9._+:-]{1,96}");
    }

    private record FusionGame(String cloud, String room) {}

    private FusionGame fusionGame(JsonNode body) {
        String[] parts = body.path("GameId").asText("").split(":", 3);
        if (parts.length != 3 || !parts[0].matches("[A-Za-z0-9-]{1,64}")
                || !parts[1].matches("[A-Za-z0-9-]+") || !settings.region.equalsIgnoreCase(parts[1])
                || parts[2].isEmpty()) return null;
        return new FusionGame(parts[0], parts[2]);
    }

    private void observeFusionCreate(JsonNode body, UUID connection) {
        String room = body.path("RoomName").asText("");
        String cloud = body.path("Cloud").textValue();
        if (connection == null || !safeProbeVersion(body) || cloud == null || !cloud.matches("[A-Za-z0-9-]{1,64}")) return;
        FusionGame game = fusionGame(body);
        if (game == null || !room.equals(game.room())) return;
        if (service.consumeProbe("fusion", connection, body.path("AuthCookie").path("proof").textValue(), room))
            log.info("Photon deployment observation channel=fusion region={} wireVersion={} cloud={} gameCloud={}",
                    settings.region, body.path("AppVersion").textValue(), cloud, game.cloud());
    }

    private ResponseEntity<?> denyFusion(String event, String reason) {
        if (settings.fusionProbeUser > 0)
            log.info("Photon admission denied channel=fusion event={} reason={}", event, reason);
        return result(false,true);
    }

    @PostMapping("/fusion/game/{event:create|join|leave}")
    public ResponseEntity<?> fusion(@PathVariable String event,@RequestHeader(value="X-SecretKey",required=false) String secret,
                                    @RequestBody JsonNode b) {
        if (!provider(secret,b,true)) return result(false,true);
        UUID connection=id(b);
        if (settings.observeFusion) {
            if ("create".equals(event)) observeFusionCreate(b, connection);
            return result(false,true);
        }
        if (connection == null) return denyFusion(event, "connection_id");
        FusionGame game = fusionGame(b);
        if (game == null) return denyFusion(event, "game_format_or_region");
        if (!settings.cloud.equals(game.cloud())) return denyFusion(event, "game_cloud");
        if ("leave".equals(event)) {
            service.leave("fusion", connection, game.room());
            return result(true,true);
        }
        if ("create".equals(event)) {
            if (!settings.region.equalsIgnoreCase(b.path("Region").textValue())) return denyFusion(event, "region");
            if (!settings.fusionWireVersion.equals(b.path("AppVersion").textValue())) return denyFusion(event, "wire_version");
            if (!settings.cloud.equals(b.path("Cloud").textValue())) return denyFusion(event, "cloud");
            if (!game.room().equals(b.path("RoomName").textValue())) return denyFusion(event, "room");
        }
        if (!service.admit("fusion", connection, b.path("AuthCookie").path("proof").textValue(), game.room(), null))
            return denyFusion(event, "grant_or_membership");
        return result(true,true);
    }

    // Each fixed diagnostic is emitted at most once per instance, including unauthenticated callbacks.
    private final Set<String> voiceProbeFailures = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void logVoiceProbeFailure(String reason) {
        if (voiceProbeFailures.add(reason))
            log.info("Photon probe denied channel=voice event=create reason={}", reason);
    }

    private void observeVoiceCreate(JsonNode body) {
        String type = body.path("Type").textValue();
        JsonNode actor = body.path("ActorNr");
        UUID connection = id(body);
        String room = body.path("GameId").asText("");
        String proof = body.path("AuthCookie").path("proof").textValue();
        if (!"Create".equals(type)) {
            logVoiceProbeFailure("Load".equals(type) ? "room_load" : "hook_type");
        } else if (!actor.isIntegralNumber() || !actor.canConvertToInt() || actor.intValue() != 1) {
            logVoiceProbeFailure("creator_actor");
        } else if (!settings.region.equalsIgnoreCase(body.path("Region").textValue())) {
            logVoiceProbeFailure("region");
        } else if (!safeProbeVersion(body)) {
            logVoiceProbeFailure("wire_version_format");
        } else if (connection == null) {
            logVoiceProbeFailure("connection_id");
        } else if (!room.startsWith("nv-voice-")) {
            logVoiceProbeFailure("room_namespace");
        } else if (proof == null || proof.isBlank()) {
            logVoiceProbeFailure("auth_cookie_missing");
        } else if (!service.consumeProbe("voice", connection, proof, room)) {
            logVoiceProbeFailure("grant_or_membership");
        } else {
            log.info("Photon deployment observation channel=voice region={} wireVersion={}",
                    settings.region, body.path("AppVersion").textValue());
        }
    }

    @PostMapping("/voice/{event:create|before-join|join|leave|close}")
    public ResponseEntity<?> voice(@PathVariable String event,@RequestHeader(value="X-SecretKey",required=false) String secret,
                                   @RequestBody JsonNode b) {
        if (!provider(secret,b,false)) {
            if (settings.observeVoice && "create".equals(event))
                logVoiceProbeFailure(secret == null ? "provider_header_missing" : "provider_auth");
            return result(false,false);
        }
        if (settings.observeVoice) {
            if ("create".equals(event)) observeVoiceCreate(b);
            return result(false,false);
        }
        if (!deployment(b, settings.voiceWireVersion)) return result(false,false);
        String room=b.path("GameId").asText();
        String type=b.path("Type").asText();
        if ("close".equals(event)) return result("Close".equals(type),false);
        UUID connection=id(b);
        if (connection==null) return result(false,false);
        String proof=b.path("AuthCookie").path("proof").textValue();
        JsonNode actorField=b.path("ActorNr");
        int actor=actorField.isIntegralNumber() && actorField.canConvertToInt() ? actorField.intValue() : 0;
        boolean accepted=switch(event) {
            case "create" -> "Create".equals(type) && actor==1 && service.admit("voice",connection,proof,room,actor);
            case "before-join" -> "BeforeJoin".equals(type) && service.admit("voice",connection,proof,room,null);
            case "join" -> "Join".equals(type) && service.bindVoiceActor(connection,room,actor);
            case "leave" -> {
                if (!"Leave".equals(type)) yield false;
                service.leave("voice",connection,room);
                yield true;
            }
            default -> false;
        };
        return result(accepted,false);
    }
}

