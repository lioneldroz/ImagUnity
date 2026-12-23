package com.imagunity.dicom.input;

import com.imagunity.domain.exam.ReceivedStudy;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Destinataire des études dans les tests : prise en charge immédiate. */
public final class TestListener {

    private TestListener() {
    }

    public static StudyListener to(Consumer<ReceivedStudy> consumer) {
        return study -> {
            consumer.accept(study);
            return CompletableFuture.completedFuture(null);
        };
    }
}
