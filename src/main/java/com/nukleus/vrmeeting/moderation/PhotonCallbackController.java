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

    private void observeFusionCreate(JsonNode body, UUID connection) {
        String room = body.path("RoomName").asText("");
        String cloud = body.path("Cloud").textValue();
        if (connection == null || !safeProbeVersion(body) || cloud == null || !cloud.matches("[A-Za-z0-9-]{1,64}")) return;
        String[] game = body.path("GameId").asText("").split(":", 3);
        if (game.length != 3 || !game[0].matches("[A-Za-z0-9-]{1,64}")
                || !settings.region.equalsIgnoreCase(game[1]) || !room.equals(game[2])) return;
        if (service.consumeProbe("fusion", connection, body.path("AuthCookie").path("proof").textValue(), room))
            log.info("Photon deployment observation channel=fusion region={} wireVersion={} cloud={} gameCloud={}",
                    settings.region, body.path("AppVersion").textValue(), cloud, game[0]);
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
        String prefix=settings.cloud+":"+settings.region+":";
        String game=b.path("GameId").asText();
        if (connection==null || !game.startsWith(prefix)) return result(false,true);
        String room=game.substring(prefix.length());
        if ("leave".equals(event)) {
            service.leave("fusion",connection,room);
            return result(true,true);
        }
        if ("create".equals(event) && (!deployment(b, settings.fusionWireVersion) || !room.equals(b.path("RoomName").textValue())
                || !settings.cloud.equals(b.path("Cloud").asText()))) return result(false,true);
        return result(service.admit("fusion",connection,b.path("AuthCookie").path("proof").textValue(),room,null),true);
    }

    @PostMapping("/voice/{event:create|before-join|join|leave|close}")
    public ResponseEntity<?> voice(@PathVariable String event,@RequestHeader(value="X-SecretKey",required=false) String secret,
                                   @RequestBody JsonNode b) {
        if (!provider(secret,b,false)) return result(false,false);
        if (settings.observeVoice) {
            if ("create".equals(event) && "Create".equals(b.path("Type").textValue())
                    && b.path("ActorNr").isIntegralNumber() && b.path("ActorNr").canConvertToInt()
                    && b.path("ActorNr").intValue() == 1 && safeProbeVersion(b)) {
                UUID connection = id(b);
                if (connection != null && service.consumeProbe("voice", connection,
                        b.path("AuthCookie").path("proof").textValue(), b.path("GameId").asText("")))
                    log.info("Photon deployment observation channel=voice region={} wireVersion={}",
                            settings.region, b.path("AppVersion").textValue());
            }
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

