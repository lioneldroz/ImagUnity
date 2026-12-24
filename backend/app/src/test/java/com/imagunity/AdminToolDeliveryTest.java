package com.imagunity;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** L'outil du responsable n'est pas livré avec la box, qui ne s'en sert pas. */
class AdminToolDeliveryTest {

    @Test
    void theBoxDoesNotCarryTheAdminTool() {
        assertThatThrownBy(() -> Class.forName("com.imagunity.directory.DirectoryAdmin"))
                .as("module directory-admin tiré par une dépendance").isInstanceOf(ClassNotFoundException.class);
    }
}
