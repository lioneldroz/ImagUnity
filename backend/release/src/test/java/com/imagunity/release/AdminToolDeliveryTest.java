package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** L'outil du responsable n'est pas livré avec le lanceur de la box, qui ne s'en sert pas. */
class AdminToolDeliveryTest {

    @Test
    void theLauncherDoesNotCarryTheAdminTool() {
        assertThatThrownBy(() -> Class.forName("com.imagunity.directory.DirectoryAdmin"))
                .as("module directory-admin tiré par une dépendance").isInstanceOf(ClassNotFoundException.class);
    }
}
