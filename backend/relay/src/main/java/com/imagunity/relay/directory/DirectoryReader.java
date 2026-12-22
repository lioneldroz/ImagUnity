package com.imagunity.relay.directory;

import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Recognition;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.context.SmartLifecycle;

/** Lecture périodique de l'annuaire : vue locale chargée depuis la base au démarrage, puis tenue à jour. */
public final class DirectoryReader implements SmartLifecycle {

    private static final System.Logger LOG = System.getLogger(DirectoryReader.class.getName());

    private final LocalDirectory directory;
    private final DirectoryClient client;
    private final Duration interval;
    private ScheduledExecutorService scheduler;

    public DirectoryReader(LocalDirectory directory, DirectoryClient client, Duration interval) {
        this.directory = directory;
        this.client = client;
        this.interval = interval;
    }

    @Override
    public synchronized void start() {
        directory.load();
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("annuaire").daemon().factory());
        scheduler.scheduleWithFixedDelay(() -> synchronize(directory, client), 0, interval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        scheduler.shutdownNow();
        scheduler = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }

    /**
     * Une lecture de l'annuaire : entrées de l'organisation, reconnaissances, entrées des partenaires. Une erreur
     * imprévue est journalisée sans sortir de la tâche planifiée, qui s'arrêterait sinon pour de bon.
     */
    static void synchronize(LocalDirectory directory, DirectoryClient client) {
        try {
            client.reading(() -> read(directory, client));
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Lecture de l'annuaire en échec, nouvel essai au prochain intervalle", e);
        }
    }

    private static void read(LocalDirectory directory, DirectoryClient client) {
        if (directory.freshnessChecked()) {
            directory.synchronizeFreshness(client::fetchFreshness);
        }
        LocalDirectory.SyncStatus status = directory.synchronize(client::fetch);
        LOG.log(Level.DEBUG, "Annuaire lu : {0} entrée(s) retenue(s)", status.accepted());
        if (directory.federated()) {
            directory.synchronizeRecognitions(client::fetchRecognitions);
            for (Recognition r : directory.activeRecognitions()) {
                String partner = r.partner().fingerprint();
                directory.synchronizePartnerFreshness(partner, () -> client.fetchPartnerFreshness(partner));
                directory.synchronizePartner(partner, () -> client.fetchPartnerEntries(partner));
            }
        }
        if (directory.incomplete()) {
            client.resetCursors();
        }
    }
}
