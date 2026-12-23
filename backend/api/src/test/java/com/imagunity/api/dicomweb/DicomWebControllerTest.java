package com.imagunity.api.dicomweb;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.api.Providers;
import com.imagunity.dicom.input.DicomInputConfig;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.web.StowService;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

class DicomWebControllerTest {

    @TempDir
    Path storage;

    @Test
    void withoutDicomInputTheEndpointAnswersNotFound() throws Exception {
        DicomWebController controller = new DicomWebController(Providers.none(StowService.class));

        var response = controller.store("IU_TO_B", new MockHttpServletRequest(), null);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).contains("désactivée");
    }

    @Test
    void requestsAreHandedToTheStowServiceWithTheAccountAsSource() throws Exception {
        DicomStoreScp scp = new DicomStoreScp(new DicomInputConfig("127.0.0.1", 1, storage, Duration.ofSeconds(1), 0),
                study -> java.util.concurrent.CompletableFuture.completedFuture(null));
        DicomWebController controller = new DicomWebController(Providers.of(StowService.class,
                new StowService(scp)));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/dicomweb/IU_TO_B/studies");
        request.setContentType("application/dicom");
        Principal pacs = () -> "pacs";

        var unsupported = controller.store("IU_TO_B", request, pacs);
        var badStudy = controller.storeStudy("IU_TO_B", "pas-un-uid",
                withType("multipart/related; type=\"application/dicom\"; boundary=x"), null);

        assertThat(unsupported.getStatusCode().value()).isEqualTo(415);
        assertThat(unsupported.getHeaders().getFirst("Content-Type")).startsWith("text/plain");
        assertThat(badStudy.getStatusCode().value()).isEqualTo(400);
    }

    private static MockHttpServletRequest withType(String type) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/dicomweb/IU_TO_B/studies/x");
        request.setContentType(type);
        return request;
    }
}
