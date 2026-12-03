package nl.vpro.hibernate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.hibernate.ScrollableResults;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ScrollableResultsIteratorTest {

    @SuppressWarnings("unchecked")
    @Test
    void rowFailingInAdapterIsSkipped() {
        AtomicInteger row = new AtomicInteger(-1);
        AtomicInteger calls = new AtomicInteger();
        int rows = 3;
        ScrollableResults<String> results = mock(ScrollableResults.class);
        when(results.next()).thenAnswer(i -> row.incrementAndGet() < rows);

        List<String> collected = new ArrayList<>();
        try (ScrollableResultsIterator<String> iterator = new ScrollableResultsIterator<>(results, r -> {
            if (calls.incrementAndGet() > 10) {
                // an Error is not swallowed by the iterator, so a regression fails instead of looping forever
                throw new AssertionError("adapter called too often, iterator does not skip failing rows");
            }
            if (row.get() == 1) {
                throw new IllegalStateException("bad row " + row.get());
            }
            return "row" + row.get();
        })) {
            iterator.forEachRemaining(collected::add);
        }
        assertThat(collected).containsExactly("row0", "row2");
        verify(results, atLeastOnce()).close();
    }

    @SuppressWarnings("unchecked")
    @Test
    void lastRowFailing() {
        AtomicInteger row = new AtomicInteger(-1);
        AtomicInteger calls = new AtomicInteger();
        ScrollableResults<String> results = mock(ScrollableResults.class);
        when(results.next()).thenAnswer(i -> row.incrementAndGet() < 2);

        List<String> collected = new ArrayList<>();
        try (ScrollableResultsIterator<String> iterator = new ScrollableResultsIterator<>(results, r -> {
            if (calls.incrementAndGet() > 10) {
                // an Error is not swallowed by the iterator, so a regression fails instead of looping forever
                throw new AssertionError("adapter called too often, iterator does not skip failing rows");
            }
            if (row.get() == 1) {
                throw new IllegalStateException("bad row");
            }
            return "row" + row.get();
        })) {
            iterator.forEachRemaining(collected::add);
            assertThat(iterator.hasNext()).isFalse();
        }
        assertThat(collected).containsExactly("row0");
    }
}
