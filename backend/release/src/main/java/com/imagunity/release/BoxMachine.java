package com.imagunity.release;

import java.io.IOException;
import java.time.Duration;

/** Ce que le lanceur voit et fait de la machine qui porte la box. */
interface BoxMachine {

    /** La box répond, et se dit en bonne santé. */
    boolean answers();

    /** La box a été arrêtée volontairement : ni en échec, ni entre deux tentatives de démarrage. */
    boolean stopped();

    /** Connexions ouvertes vers l'entrée DICOM de la box : des envois en cours. */
    int receptions() throws IOException;

    /** Redémarre la box, et attend qu'elle soit lancée. */
    void restart() throws IOException;

    /** Temps écoulé depuis un instant fixe, insensible à une remise à l'heure de l'horloge. */
    Duration uptime();

    void pause(Duration duration);
}
