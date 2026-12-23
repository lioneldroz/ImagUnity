package com.imagunity.domain.exam;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class StudyRestorerTest {

    @Test
    void aStoppedPacsIsNamedAndWorthAnotherTryByDefault() {
        IOException cause = new IOException("connexion refusée");
        PacsUnavailableException stopped = new PacsUnavailableException("PACS_B", "PACS_B injoignable", cause);
        StudyRestorer restorer = (origin, study, instances) -> { };

        assertThat(stopped).hasMessage("PACS_B injoignable").hasCause(cause);
        assertThat(restorer.reachable(stopped.pacs())).isTrue();
    }
}
