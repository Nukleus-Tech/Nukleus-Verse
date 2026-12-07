package com.nukleus.vrmeeting.moderation;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ModerationPhotonConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
        .withInitializer(app -> app.getBeanFactory().registerSingleton(
            "photonIdentityService", mock(PhotonIdentityService.class)))
        .withUserConfiguration(PhotonSettings.class, PhotonClientController.class, PhotonCallbackController.class);

    @Test void ticketAndCallbackControllersAreAbsentByDefault() {
        context.run(app -> {
            assertThat(app).doesNotHaveBean(PhotonClientController.class);
            assertThat(app).doesNotHaveBean(PhotonCallbackController.class);
        });
    }

    @Test void cloudRunVariableNamesEnableRoutesAndAllowIndependentWireVersions() {
        var enabled = context.withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("syntheticPhoton", Map.of(
                "NUKLEUS_PHOTON_ENABLED", "true",
                "NUKLEUS_PHOTON_FUSION_APP", UUID.randomUUID().toString(),
                "NUKLEUS_PHOTON_VOICE_APP", UUID.randomUUID().toString(),
                "NUKLEUS_PHOTON_REGION", "asia",
                "NUKLEUS_PHOTON_VERSION", "test-input",
                "NUKLEUS_PHOTON_CLOUD", "test",
                "NUKLEUS_PHOTON_FUSION_SECRET", UUID.randomUUID().toString(),
                "NUKLEUS_PHOTON_VOICE_SECRET", UUID.randomUUID().toString()
            ))));
        enabled.run(app -> {
            assertThat(app).hasSingleBean(PhotonClientController.class).hasSingleBean(PhotonCallbackController.class);
            var settings = app.getBean(PhotonSettings.class);
            assertThat(settings.fusionWireVersion).isEqualTo("test-input");
            assertThat(settings.voiceWireVersion).isEqualTo("test-input");
        });
        var members = enabled.withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("fusionMembers", Map.of(
                "NUKLEUS_PHOTON_FUSION_ALL_MEMBERS","true","NUKLEUS_PHOTON_PROBE_USER","6"
            ))));
        members.run(app -> assertThat(app).hasFailed());
        members.withPropertyValues("nukleus.photon.fusion.wire.version=verified").run(app -> {
            var settings = app.getBean(PhotonSettings.class);
            assertThat(settings.requiredProbeUser("fusion")).isZero();
            assertThat(settings.requiredProbeUser("voice")).isEqualTo(6);
            assertThat(settings.observeVoice).isTrue();
        });
        var pair = members.withPropertyValues("nukleus.photon.fusion.wire.version=verified")
            .withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("voicePeer", Map.of("NUKLEUS_PHOTON_VOICE_PEER_USER", "7"))));
        pair.run(app -> assertThat(app).hasFailed());
        pair.withPropertyValues("nukleus.photon.voice.wire.version=verified_V").run(app -> {
            var settings = app.getBean(PhotonSettings.class);
            assertThat(settings.alternateProbeUser("voice")).isEqualTo(7);
            assertThat(settings.requiredProbeUser("voice")).isEqualTo(6);
            assertThat(settings.alternateProbeUser("fusion")).isZero();
            assertThat(settings.observeVoice).isFalse();
        });
        for (String invalidPrimary : new String[]{"0", "7"}) {
            enabled.withPropertyValues("nukleus.photon.probe.user=" + invalidPrimary,
                    "nukleus.photon.voice.peer.user=7", "nukleus.photon.voice.wire.version=pinned")
                .run(app -> assertThat(app).hasFailed());
        }
        enabled.withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("syntheticWireVersions", Map.of(
                "NUKLEUS_PHOTON_FUSION_WIRE_VERSION", "test-input_F",
                "NUKLEUS_PHOTON_VOICE_WIRE_VERSION", "test-input_V"
            )))).run(app -> {
                var settings = app.getBean(PhotonSettings.class);
                assertThat(settings.version).isEqualTo("test-input");
                assertThat(settings.fusionWireVersion).isEqualTo("test-input_F");
                assertThat(settings.voiceWireVersion).isEqualTo("test-input_V");
            });
    }
}
