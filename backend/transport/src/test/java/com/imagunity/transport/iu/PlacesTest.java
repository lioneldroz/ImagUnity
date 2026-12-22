package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** Places de réception : ordre d'arrivée, et reprise prioritaire d'une réception qui a rendu sa place. */
class PlacesTest {

    private final List<String> order = new CopyOnWriteArrayList<>();

    private Thread waiting(Places.Place place, String name) throws InterruptedException {
        Thread thread = Thread.ofPlatform().start(() -> {
            try {
                place.acquire();
                order.add(name);
                place.release();
            } catch (InterruptedException e) {
                order.add(name + " interrompu");
            }
        });
        for (int i = 0; i < 500 && thread.getState() != Thread.State.WAITING; i++) {
            Thread.sleep(5);
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.WAITING);
        return thread;
    }

    @Test
    void aReceptionThatGaveItsPlaceBackResumesBeforeTheNewOnes() throws Exception {
        Places places = new Places(1);
        Places.Place started = places.new Place();
        started.acquire();
        started.acquire(); // déjà prise : sans effet
        started.release();
        started.release(); // déjà rendue : pas de place en plus
        Places.Place current = places.new Place();
        current.acquire();

        Thread first = waiting(places.new Place(), "première");
        Thread second = waiting(places.new Place(), "seconde");
        Thread interrupted = waiting(places.new Place(), "arrêtée");
        Thread resumed = waiting(started, "reprise");
        interrupted.interrupt();
        interrupted.join(Duration.ofSeconds(5));
        current.release();
        for (Thread thread : List.of(first, second, resumed)) {
            assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        }
        assertThat(order).containsExactly("arrêtée interrompu", "reprise", "première", "seconde");
    }
}
