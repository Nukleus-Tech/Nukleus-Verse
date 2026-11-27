package com.nukleus.vrmeeting.moderation;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="nukleus.photon.enabled", havingValue="true")
final class PhotonSettings {
    final UUID fusionApp, voiceApp;
    final String region, version, cloud, fusionSecret, voiceSecret;
    final String fusionWireVersion, voiceWireVersion;
    PhotonSettings(@Value("${nukleus.photon.fusion.app}") UUID fusionApp,
                   @Value("${nukleus.photon.voice.app}") UUID voiceApp,
                   @Value("${nukleus.photon.region}") String region,
                   @Value("${nukleus.photon.version}") String version,
                   @Value("${nukleus.photon.fusion.wire.version:${nukleus.photon.version}}") String fusionWireVersion,
                   @Value("${nukleus.photon.voice.wire.version:${nukleus.photon.version}}") String voiceWireVersion,
                   @Value("${nukleus.photon.cloud}") String cloud,
                   @Value("${nukleus.photon.fusion.secret}") String fusionSecret,
                   @Value("${nukleus.photon.voice.secret}") String voiceSecret) {
        if (fusionApp.equals(voiceApp) || fusionSecret.length()<32 || voiceSecret.length()<32
                || fusionSecret.equals(voiceSecret) || !region.matches("[a-z0-9-]+")
                || !cloud.matches("[a-zA-Z0-9-]+") || !version.matches("[a-zA-Z0-9._-]+")
                || fusionWireVersion.isBlank() || voiceWireVersion.isBlank())
            throw new IllegalArgumentException("Invalid Photon app, room scope or callback configuration");
        this.fusionApp=fusionApp; this.voiceApp=voiceApp; this.region=region; this.version=version;
        this.cloud=cloud; this.fusionSecret=fusionSecret; this.voiceSecret=voiceSecret;
        this.fusionWireVersion=fusionWireVersion; this.voiceWireVersion=voiceWireVersion;
    }
    static String room(String meeting, String channel) { return "nv-" + channel + "-" + meeting; }
}

