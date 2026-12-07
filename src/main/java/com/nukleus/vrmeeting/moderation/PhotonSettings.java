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
    final long probeUser;
    final long fusionProbeUser;
    final long voicePeerUser;
    final boolean observeFusion, observeVoice;
    PhotonSettings(@Value("${nukleus.photon.fusion.app}") UUID fusionApp,
                   @Value("${nukleus.photon.voice.app}") UUID voiceApp,
                   @Value("${nukleus.photon.region}") String region,
                   @Value("${nukleus.photon.version}") String version,
                   @Value("${nukleus.photon.fusion.wire.version:#{null}}") String fusionWireVersion,
                   @Value("${nukleus.photon.voice.wire.version:#{null}}") String voiceWireVersion,
                   @Value("${nukleus.photon.cloud:}") String cloud,
                   @Value("${nukleus.photon.fusion.secret}") String fusionSecret,
                   @Value("${nukleus.photon.voice.secret}") String voiceSecret,
                   @Value("${nukleus.photon.probe.user:0}") long probeUser,
                   @Value("${nukleus.photon.fusion.all.members:false}") boolean fusionAllMembers,
                   @Value("${nukleus.photon.voice.peer.user:0}") long voicePeerUser) {
        this.probeUser = probeUser;
        this.voicePeerUser = voicePeerUser;
        if (voicePeerUser < 0 || (voicePeerUser > 0 && (probeUser <= 0 || voicePeerUser == probeUser
                || voiceWireVersion == null || voiceWireVersion.isBlank())))
            throw new IllegalArgumentException("Voice pair requires two distinct test accounts and an explicit Voice wire version");
        if (fusionAllMembers && (cloud.isBlank() || fusionWireVersion == null || fusionWireVersion.isBlank()))
            throw new IllegalArgumentException("General Fusion access requires explicit cloud and wire version");
        this.fusionProbeUser = fusionAllMembers ? 0 : probeUser;
        if (fusionWireVersion == null) fusionWireVersion = probeUser == 0 ? version : "";
        if (voiceWireVersion == null) voiceWireVersion = probeUser == 0 ? version : "";
        observeFusion = probeUser > 0 && cloud.isEmpty() && fusionWireVersion.isEmpty();
        observeVoice = probeUser > 0 && voiceWireVersion.isEmpty();
        if (fusionApp.equals(voiceApp) || fusionSecret.length()<32 || voiceSecret.length()<32
                || fusionSecret.equals(voiceSecret) || !region.matches("[a-z0-9-]+")
                || probeUser < 0 || !version.matches("[a-zA-Z0-9._-]+")
                || (!observeFusion && (!cloud.matches("[a-zA-Z0-9-]+") || fusionWireVersion.isBlank()))
                || (!observeVoice && voiceWireVersion.isBlank()))
            throw new IllegalArgumentException("Invalid Photon app, room scope or callback configuration");
        this.fusionApp=fusionApp; this.voiceApp=voiceApp; this.region=region; this.version=version;
        this.cloud=cloud; this.fusionSecret=fusionSecret; this.voiceSecret=voiceSecret;
        this.fusionWireVersion=fusionWireVersion; this.voiceWireVersion=voiceWireVersion;
    }
    long requiredProbeUser(String channel) {
        return "fusion".equals(channel) ? fusionProbeUser : probeUser;
    }

    long alternateProbeUser(String channel) {
        return "voice".equals(channel) && voicePeerUser > 0 ? voicePeerUser : requiredProbeUser(channel);
    }

    static String room(String meeting, String channel) { return "nv-" + channel + "-" + meeting; }
}

