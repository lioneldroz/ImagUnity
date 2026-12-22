package com.imagunity.directory;

import com.imagunity.directory.admin.AdminTool;

/** Point de lancement de l'outil du responsable, nommé dans les scripts et les guides : voir {@link AdminTool}. */
public final class DirectoryAdmin {

    private DirectoryAdmin() {
    }

    public static void main(String[] args) {
        AdminTool.main(args);
    }
}
