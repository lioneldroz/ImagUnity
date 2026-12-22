package com.imagunity.transport.iu;

import com.imagunity.transport.iu.file.IuFileDownloader;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Places de réception simultanées. Une réception qui attend (émetteur arrêté, relais injoignable) rend sa place, puis
 * la reprend avant les réceptions qui n'ont pas commencé ; ces dernières passent dans l'ordre où elles sont confiées
 * (les prioritaires d'abord).
 */
final class Places {

    private final Deque<Object> waiting = new ArrayDeque<>();
    private int free;

    Places(int count) {
        this.free = count;
    }

    /** Place d'une réception, à prendre au début et à rendre à la fin ; prise ou rendue deux fois de suite : sans effet. */
    final class Place implements IuFileDownloader.Turn {

        private boolean held;
        private boolean started;

        @Override
        public void acquire() throws InterruptedException {
            synchronized (Places.this) {
                if (held) {
                    return;
                }
                Object ticket = new Object();
                if (started) {
                    waiting.addFirst(ticket);
                } else {
                    waiting.addLast(ticket);
                }
                try {
                    while (free == 0 || waiting.peekFirst() != ticket) {
                        Places.this.wait();
                    }
                    free--;
                    held = true;
                    started = true;
                } finally {
                    waiting.remove(ticket);
                    Places.this.notifyAll();
                }
            }
        }

        @Override
        public void release() {
            synchronized (Places.this) {
                if (held) {
                    held = false;
                    free++;
                    Places.this.notifyAll();
                }
            }
        }
    }
}
