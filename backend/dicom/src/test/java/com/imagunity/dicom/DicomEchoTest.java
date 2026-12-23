package com.imagunity.dicom;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.dicom.input.DicomInputConfig;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.TestInput;
import com.imagunity.dicom.input.TestListener;
import com.imagunity.dicom.input.TestPorts;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DicomEchoTest {

    @TempDir
    Path storage;

    @Test
    void answeringDeviceSucceedsAndRefusalsAreExplained() throws IOException {
        int port = freePort();
        DicomStoreScp scp = new DicomStoreScp(new DicomInputConfig("127.0.0.1", port, storage,
                Duration.ofMillis(400), 0), TestListener.to(s -> { }));
        scp.central(TestInput.of(Set.of("BOX_NORD"), Map.of("PACS_NORD", "box-b")).supplier());
        TestPorts.start(scp);
        try {
            assertThat(DicomEcho.echo("127.0.0.1", port, "PACS_NORD", "BOX_NORD", Duration.ofSeconds(5))).isEmpty();
            assertThat(DicomEcho.echo("127.0.0.1", port, "PACS_NORD", "INCONNU", Duration.ofSeconds(5)))
                    .hasValueSatisfying(r -> assertThat(r).contains("association refusée")
                            .contains("ne reconnaît pas l'AET de la box"));
            assertThat(DicomEcho.echo("127.0.0.1", port, "AUTRE", "BOX_NORD", Duration.ofSeconds(5)))
                    .hasValueSatisfying(r -> assertThat(r).contains("association refusée")
                            .contains("l'AET saisi pour l'appareil"));
        } finally {
            scp.stop();
        }
        assertThat(DicomEcho.echo("127.0.0.1", freePort(), "PACS_NORD", "BOX_NORD", Duration.ofSeconds(2)))
                .hasValueSatisfying(r -> assertThat(r).contains("connexion refusée"));
        assertThat(DicomEcho.echo("hote-inexistant.invalid", 104, "PACS_NORD", "BOX_NORD", Duration.ofSeconds(2)))
                .hasValueSatisfying(r -> assertThat(r).startsWith("adresse introuvable"));
        assertThat(DicomEcho.echo("127.0.0.1", freePort(), "PACS_NORD", "BOX_NORD"))
                .hasValueSatisfying(r -> assertThat(r).contains("connexion refusée"));
    }

    @Test
    void failuresAreExplainedInPlainWords() {
        assertThat(DicomEcho.reason(new SocketTimeoutException())).contains("pas de réponse dans le délai");
        assertThat(DicomEcho.reason(new IOException("Read timed out"))).contains("pas de réponse dans le délai");
        assertThat(DicomEcho.reason(new IOException("Connection refused: connect")))
                .contains("connexion refusée");
        assertThat(DicomEcho.reason(new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT,
                AAssociateRJ.SOURCE_SERVICE_PROVIDER_ACSE, 2))).startsWith("association refusée")
                .doesNotContain("AET");
        assertThat(DicomEcho.reason(new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT,
                AAssociateRJ.SOURCE_SERVICE_USER, AAssociateRJ.REASON_NO_REASON_GIVEN)))
                .startsWith("association refusée");
        assertThat(DicomEcho.reason(new IllegalStateException())).isEqualTo("IllegalStateException");
        assertThat(DicomEcho.reason(new IOException("x".repeat(500)))).hasSize(200);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
