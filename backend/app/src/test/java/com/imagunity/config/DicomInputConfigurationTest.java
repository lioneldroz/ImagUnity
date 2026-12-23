package com.imagunity.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.StudyListener;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.orchestration.PeerSecurity;
import com.imagunity.orchestration.SendOrchestrator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;

/** Câblage de l'entrée DICOM, sans contexte Spring. */
class DicomInputConfigurationTest {

    /** Études prises en charge aussitôt. */
    private static final StudyListener HANDLED = study -> CompletableFuture.completedFuture(null);

    private static final DicomLimitsProperties LIMITS = new DicomLimitsProperties(
            DataSize.ofGigabytes(4), 32, Duration.ofMinutes(2),
            Duration.ofSeconds(10), Set.of("127.0.0.1"));


    @TempDir
    Path storage;

    private final DicomInputConfiguration configuration = new DicomInputConfiguration();

    private DicomProperties properties(int port) {
        return new DicomProperties(true, "127.0.0.1", port, storage, Duration.ofSeconds(1), DataSize.ofMegabytes(1));
    }

    @Test
    void formerLocalRoutingSettingsAreReportedAsIgnored() {
        assertThat(DicomInputConfiguration.leftoverSettings(new MockEnvironment())).isEmpty();
        assertThat(DicomInputConfiguration.leftoverSettings(new MockEnvironment()
                .withProperty("imagunity.dicom.routing-aet", " "))).as("vide : rien à retirer").isEmpty();

        assertThat(DicomInputConfiguration.leftoverSettings(new MockEnvironment()
                .withProperty("imagunity.dicom.allowed-calling-aets", "ORTHANC_A")
                .withProperty("imagunity.dicom.routes[0].called-aet", "IU_TO_B")
                .withProperty("imagunity.dicom.routing-aet", "IU_AUTO")
                .withProperty("imagunity.dicom.rules[0].name", "irm")))
                .containsExactly("imagunity.dicom.allowed-calling-aets", "imagunity.dicom.routes",
                        "imagunity.dicom.routing-aet", "imagunity.dicom.rules");
    }

    @Test
    void formerSettingsGivenAsEnvironmentVariablesAreFoundToo() {
        var environment = new StandardEnvironment();
        String variables = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        // Remplace les variables de la machine par celles-ci, lues comme le serait box.env.
        environment.getPropertySources().replace(variables, new SystemEnvironmentPropertySource(variables, Map.of(
                        "IMAGUNITY_DICOM_ALLOWED_CALLING_AETS", "PACS_SITE_A",
                        "IMAGUNITY_DICOM_ROUTES_0_CALLED_AET", "IU_TO_B",
                        "IMAGUNITY_DICOM_ROUTING_AET", "IU_AUTO",
                        "IMAGUNITY_DICOM_RULES_0_NAME", "irm")));
        ConfigurationPropertySources.attach(environment);

        assertThat(DicomInputConfiguration.leftoverSettings(environment)).containsExactly(
                "imagunity.dicom.allowed-calling-aets", "imagunity.dicom.routes", "imagunity.dicom.routing-aet",
                "imagunity.dicom.rules");
    }

    @Test
    void lifecycleStartsAndStopsTheScp() throws IOException {
        DicomStoreScp scp = configuration.dicomStoreScp(properties(freePort()), LIMITS, HANDLED,
                new MockEnvironment().withProperty("imagunity.dicom.routing-aet", "IU_AUTO"));
        SmartLifecycle lifecycle = configuration.dicomInputLifecycle(scp);

        lifecycle.start();
        assertThat(lifecycle.isRunning()).isTrue();

        lifecycle.stop();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void lifecycleFailsWhenPortIsTaken() throws IOException {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            DicomStoreScp scp = configuration.dicomStoreScp(properties(taken.getLocalPort()), LIMITS, HANDLED,
                    new MockEnvironment());
            SmartLifecycle lifecycle = configuration.dicomInputLifecycle(scp);

            assertThatThrownBy(lifecycle::start)
                    .isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("entrée DICOM");
            assertThat(lifecycle.isRunning()).isFalse();
            scp.stop();
        }
    }

    @Test
    void receivedStudiesGoToTheOrchestrator() {
        Instant now = Instant.now();
        ReceivedStudy study = new ReceivedStudy("2.25.1", "IU_TO_B", "box-b", Set.of("ORTHANC_A"),
                List.of(new ReceivedInstance("1.2", "2.25.1.1.1", "2.25.1.1", "1.2", Path.of("x.dcm"), 10)), now, now);
        List<Runnable> scheduled = new ArrayList<>();
        var orchestrator = new SendOrchestrator(null, null, null, null, storage,
                scheduled::add, Clock.systemUTC(), PeerSecurity.none());

        configuration.studyListener(orchestrator).studyReceived(study);

        assertThat(scheduled).as("étude confiée au fil de l'orchestrateur").hasSize(1);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
