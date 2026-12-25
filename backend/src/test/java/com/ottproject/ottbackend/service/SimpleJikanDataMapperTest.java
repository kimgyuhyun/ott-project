package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 수집한 작품의 관람등급 변환을 고정한다. 값은 Jikan 이 쓰는 등급 문자열이다. */
class SimpleJikanDataMapperTest {

    private final SimpleJikanDataMapper mapper = new SimpleJikanDataMapper();

    @ParameterizedTest
    @CsvSource({
        "G - All Ages, 전체 이용가",
        "PG - Children, 전체 이용가",
        "PG-13 - Teens 13 or older, 12세이상",
    })
    @DisplayName("관람등급을 우리 표기로 바꾼다")
    void convertsAgeRating(String jikanRating, String expected) {
        assertThat(mapper.mapToAnime(Map.of("title", "작품", "rating", jikanRating))
                        .getAgeRating())
                .isEqualTo(expected);
    }
}
