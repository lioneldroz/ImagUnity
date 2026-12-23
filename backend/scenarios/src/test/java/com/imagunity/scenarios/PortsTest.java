package com.imagunity.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Ports du banc : le système ne doit pas pouvoir les donner à une autre connexion. */
class PortsTest {

    @Test
    void thePortsOfTheBenchAreNeverHandedOutByTheSystem() {
        // Premier port que Linux attribue de lui-même : 32768 ; 49152 sous Windows et macOS.
        assertThat(IntStream.range(0, 50).mapToObj(i -> Ports.free()))
                .doesNotHaveDuplicates().allSatisfy(port -> assertThat(port).isBetween(1024, 32767));
    }

    @Test
    void aPortAlreadyInUseIsSkipped() throws Exception {
        try (ServerSocket taken = new ServerSocket(Ports.free() + 1, 1, InetAddress.getByName("127.0.0.1"))) {
            assertThat(Ports.free()).isNotEqualTo(taken.getLocalPort());
        }
    }
}
