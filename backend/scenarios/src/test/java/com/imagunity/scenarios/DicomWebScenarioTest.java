package com.imagunity.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Scénarios DICOMweb : le PACS de A dépose l'examen par HTTP (STOW-RS) au lieu du C-STORE ; il arrive de la même
 * façon dans le PACS de B. Les dépôts mal authentifiés ou mal adressés sont refusés et rien ne part.
 */
class DicomWebScenarioTest {

    private static Bench bench;
    private static Box a;
    private static Box b;

    @BeforeAll
    static void start() {
        bench = new Bench();
        a = bench.box(Box.Spec.of("box-a").route("IU_TO_B", "box-b"));
        b = bench.box(Box.Spec.of("box-b"));
        bench.responsible.enroll(a);
        bench.responsible.enroll(b);
        bench.pair(a, b, "box-b");
        bench.configure();
    }

    @AfterAll
    static void stop() {
        if (bench != null) {
            bench.close();
        }
    }

    @Test
    void anExamDepositedByStowRsReachesThePacsOfTheOtherSite() {
        Studies.Study study = Studies.ct(2, 3);

        HttpResponse<String> response = a.dicomWeb.stow("IU_TO_B", study);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/dicom+json");
        study.sopInstanceUids().forEach(uid -> assertThat(response.body()).contains(uid));
        Waits.await(() -> "ACKNOWLEDGED".equals(a.console.sentState(study.uid())), "accusé de B reçu par A");
        assertThat(b.pacs.study(study.uid())).hasSize(6);
        for (var original : study.instances()) {
            assertThat(Studies.pixels(b.pacs.instance(original.getString(Tag.SOPInstanceUID))))
                    .isEqualTo(Studies.pixels(original));
        }
    }

    @Test
    void stowRsToAStudyUrlRefusesInstancesOfAnotherStudy() {
        Studies.Study study = Studies.ct(1, 2);
        String otherStudy = Studies.uid();

        // POST /dicomweb/IU_TO_B/studies/<UID d'une autre étude> : chaque instance est refusée, rien ne part.
        HttpResponse<String> response = a.dicomWeb.stowRaw("/dicomweb/IU_TO_B/studies/" + otherStudy, StowClient.MULTIPART,
                StowClient.multipart(study), StowClient.ACCOUNT);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
        Waits.never(() -> a.console.sentTransfer(study.uid()).isPresent() || a.console.sentTransfer(otherStudy).isPresent(),
                "transfert d'une étude refusée", Duration.ofSeconds(3));
    }

    @Test
    void stowRsToTheRightStudyUrlIsAccepted() {
        Studies.Study study = Studies.ct(1, 2);

        HttpResponse<String> response = a.dicomWeb.stowRaw("/dicomweb/IU_TO_B/studies/" + study.uid(), StowClient.MULTIPART,
                StowClient.multipart(study), StowClient.ACCOUNT);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Waits.await(() -> b.pacs.study(study.uid()).size() == 2, "examen restitué dans le PACS de B");
    }

    @Test
    void aDepositWithAWrongPasswordIsRefusedAndNothingIsSent() {
        Studies.Study study = Studies.ct(1, 1);

        assertThat(a.dicomWeb.stow("IU_TO_B", study, StowClient.USER + ":mauvais").statusCode()).isEqualTo(401);
        assertThat(a.dicomWeb.stow("IU_TO_B", study, null).statusCode()).as("sans compte").isEqualTo(401);

        Waits.never(() -> a.console.sentTransfer(study.uid()).isPresent(), "transfert d'un dépôt refusé",
                Duration.ofSeconds(3));
    }

    @Test
    void theOperatorAccountCannotDepositExams() {
        Studies.Study study = Studies.ct(1, 1);

        // Comptes séparés : le compte de la console n'a pas le rôle DICOMweb.
        assertThat(a.dicomWeb.stow("IU_TO_B", study, BoxConsole.USER + ":" + BoxConsole.PASSWORD).statusCode())
                .isEqualTo(403);
    }

    @Test
    void aDepositToAnUnknownDestinationIsRefused() {
        Studies.Study study = Studies.ct(1, 2);

        HttpResponse<String> response = a.dicomWeb.stow("IU_INCONNU", study);

        assertThat(response.statusCode()).as("adresse erronée, refusée sans lire les instances").isEqualTo(404);
        assertThat(response.body()).contains("Destination DICOM inconnue : IU_INCONNU");
        Waits.never(() -> a.console.sentTransfer(study.uid()).isPresent(), "transfert vers une destination inconnue",
                Duration.ofSeconds(3));
    }

    @Test
    void aDepositThatIsNotDicomIsRefused() {
        HttpResponse<String> response = a.dicomWeb.stowRaw("/dicomweb/IU_TO_B/studies", "application/json", "{}".getBytes(),
                StowClient.ACCOUNT);

        assertThat(response.statusCode()).isEqualTo(415);
    }

    @Test
    void aTruncatedMultipartBodyIsRefused() {
        byte[] full = StowClient.multipart(Studies.ct(1, 1));
        byte[] truncated = java.util.Arrays.copyOf(full, 200); // coupé au milieu de la première instance

        HttpResponse<String> response = a.dicomWeb.stowRaw("/dicomweb/IU_TO_B/studies", StowClient.MULTIPART, truncated,
                StowClient.ACCOUNT);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(409); // instance refusée, compte et adresse admis
    }
}
