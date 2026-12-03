package nl.vpro.util;

import java.util.*;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HelperTest {

    @Test
    void firstNonNullList() {
        assertThat(Helper.firstNonNull(Arrays.asList(null, "a", "b"))).isEqualTo("a");
        assertThat(Helper.firstNonNull(Arrays.<String>asList(null, null))).isNull();
        assertThat(Helper.firstNonNull((List<String>) null)).isNull();
    }

    @Test
    void firstNonNullSet() {
        Set<String> set = new LinkedHashSet<>(Arrays.asList(null, "a", "b"));
        assertThat(Helper.firstNonNull(set)).isEqualTo("a");
    }

    @Test
    void compareNulls() {
        assertThat(Helper.compare(null, null)).isZero();
        assertThat(Helper.compare(null, "a")).isNegative();
        assertThat(Helper.compare("a", null)).isPositive();
        assertThat(Helper.compare("a", "b")).isNegative();
    }

    @Test
    void sortingWithNullsDoesNotViolateContract() {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            list.add(i % 3 == 0 ? null : "v" + (i % 7));
        }
        list.sort(Helper::compare);
        assertThat(list.subList(0, 34)).containsOnlyNulls();
    }
}
