package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.TrustException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Bloc « history » de la configuration centralisée : conservation de l'historique des transferts. */
class CentralHistoryTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final HybridKeyPair KEYS = HybridKeyPair.generate();

    private static CentralConfiguration draft(CentralConfiguration.History history) {
        return CentralConfiguration.draft("chu-exemple", CentralConfiguration.Target.everyone(), 3, NOW, null, null,
                null, null, null, history);
    }

    private static CentralConfiguration.History history(Integer days, String purgeAt) {
        return new CentralConfiguration.History(days, purgeAt);
    }

    @Test
    void theHistoryBlockIsSignedVerifiedAndDescribed() {
        CentralConfiguration read = CentralConfiguration.verify(draft(history(3650, "22:30")).sign(KEYS),
                "chu-exemple", KEYS.publicKey(), Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(read.history()).isEqualTo(history(3650, "22:30"));
        assertThat(read.describe()).contains("historique : 3650 jours");
        assertThat(draft(history(30, null)).toJson()).contains("\"history\":{\"keepDays\":30}");
        assertThat(draft(history(7300, "00:00")).history().keepDays()).isEqualTo(7300);
    }

    @Test
    void aDurationOrATimeOutOfBoundsIsRefused() {
        for (Integer days : new Integer[] {null, 0, 29, 7301}) {
            assertThatThrownBy(() -> draft(history(days, null))).isInstanceOf(TrustException.class)
                    .hasMessageContaining("de 30 à 7300 jours");
        }
        for (String time : new String[] {"", "3:00", "24:00", "12:60", "03:00:00"}) {
            assertThatThrownBy(() -> draft(history(365, time))).isInstanceOf(TrustException.class)
                    .hasMessageContaining("heure de purge invalide");
        }
    }
}
