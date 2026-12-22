package com.imagunity.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OpaqueIdsTest {

    @Test
    void eachIdentifierHasItsOwnForm() {
        String id = OpaqueIds.id();
        String capability = OpaqueIds.capability();

        assertThat(id).hasSize(22).isNotEqualTo(OpaqueIds.id());
        assertThat(capability).hasSize(43).isNotEqualTo(OpaqueIds.capability());
        assertThat(OpaqueIds.isId(id)).isTrue();
        assertThat(OpaqueIds.isCapability(capability)).isTrue();
        for (String wrong : new String[] {null, "", "court", capability, id.substring(1) + "+", id + "\n"}) {
            assertThat(OpaqueIds.isId(wrong)).as("%s", wrong).isFalse();
        }
        assertThat(OpaqueIds.isCapability(id)).isFalse();
        assertThat(OpaqueIds.isCapability(null)).isFalse();
    }

    @Test
    void aDigestIsLowercaseHexadecimal() {
        assertThat(Codec.isSha256("0123456789abcdef".repeat(4))).isTrue();
        for (String wrong : new String[] {null, "", "0".repeat(63), "0".repeat(65), "A".repeat(64)}) {
            assertThat(Codec.isSha256(wrong)).as("%s", wrong).isFalse();
        }
    }
}
