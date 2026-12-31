package com.sonofnos.remit;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class UnitTest {
    @Test
    void aCreditTransferSurvivesTheRoundTripIncludingAwkwardCharacters() {
        var t = new Iso20022.Transfer("abc", "USD", new BigDecimal("6.50"), "A & <B> Ltd", "US1234567890", "CHASUS33");
        assertThat(Iso20022.readPacs008(Iso20022.pacs008(t))).isEqualTo(t);
    }

    @Test
    void screeningAllowsATypoButNotADifferentName() {
        var s = new Screening();
        assertThat(s.matches("Ivan Blokedov")).isTrue();
        assertThat(s.matches("Maria Testsanction Jr")).isTrue();
        assertThat(s.matches("Ivan Petrov")).isFalse();
    }
}
