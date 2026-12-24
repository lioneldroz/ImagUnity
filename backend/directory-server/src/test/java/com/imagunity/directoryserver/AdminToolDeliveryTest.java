package com.imagunity.directoryserver;

import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.Test;

/** L'outil du responsable se lance depuis le jar du service d'annuaire (guides, scripts du poste du responsable). */
class AdminToolDeliveryTest {

    @Test
    void theDirectoryCarriesTheAdminTool() {
        assertThatCode(() -> Class.forName("com.imagunity.directory.DirectoryAdmin")).doesNotThrowAnyException();
    }
}
