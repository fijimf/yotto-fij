package com.yotto.basketball.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class BeatChalkBackstopTest {

    /** First NCAA tournament tip (UTC) of each season on file: the backstop must fall on that day, before it. */
    @ParameterizedTest
    @CsvSource({"2022,2022-03-15T22:40", "2023,2023-03-14T22:40", "2024,2024-03-19T22:40",
            "2025,2025-03-18T22:40", "2026,2026-03-17T22:40"})
    void backstop_isNoonEasternOnFirstFourTuesday(int year, String firstTipUtc) {
        LocalDateTime tip = LocalDateTime.parse(firstTipUtc);
        LocalDateTime backstop = BeatChalkService.backstopLock(year);
        assertThat(backstop.toLocalDate()).isEqualTo(tip.toLocalDate());
        assertThat(backstop).isBefore(tip);
        assertThat(backstop.getHour()).isEqualTo(16);   // noon EDT
    }
}
