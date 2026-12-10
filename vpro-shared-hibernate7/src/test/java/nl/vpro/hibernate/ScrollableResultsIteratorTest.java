package nl.vpro.hibernate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.hibernate.ScrollableResults;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ScrollableResultsIteratorTest {

    @SuppressWarnings("unchecked")
    @Test
    void rowFailingInAdapterPropagatesAndClosesResults() {
        AtomicInteger row = new AtomicInteger(-1);
        ScrollableResults<String> results = mock(ScrollableResults.class);
        when(results.next()).thenAnswer(i -> row.incrementAndGet() < 3);
        IllegalStateException failure = new IllegalStateException("bad row 1");

        try (ScrollableResultsIterator<String> iterator = new ScrollableResultsIterator<>(results, r -> {
            if (row.get() == 1) {
                throw failure;
            }
            return "row" + row.get();
        })) {
            assertThat(iterator.next()).isEqualTo("row0");
            assertThatThrownBy(iterator::hasNext).isSameAs(failure);
            assertThat(iterator.hasNext()).isFalse();
        }
        verify(results).close();
        verify(results, times(2)).next();
    }

    @SuppressWarnings("unchecked")
    @Test
    void failureOnFirstRowLeavesIteratorTerminal() {
        AtomicInteger row = new AtomicInteger(-1);
        ScrollableResults<String> results = mock(ScrollableResults.class);
        when(results.next()).thenAnswer(i -> row.incrementAndGet() < 1);
        IllegalArgumentException failure = new IllegalArgumentException("bad first row");

        try (ScrollableResultsIterator<String> iterator = new ScrollableResultsIterator<>(results, r -> {
            throw failure;
        })) {
            assertThatThrownBy(iterator::hasNext).isSameAs(failure);
            assertThat(iterator.hasNext()).isFalse();
        }
        verify(results).close();
        verify(results).next();
    }
}
