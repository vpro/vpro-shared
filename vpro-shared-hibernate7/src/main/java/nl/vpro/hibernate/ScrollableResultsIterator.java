package nl.vpro.hibernate;

import lombok.extern.slf4j.Slf4j;

import java.util.NoSuchElementException;
import java.util.function.Function;

import org.hibernate.ScrollableResults;
import org.meeuw.collections.CloseableIterator;


/**

 * @author Michiel Meeuwissen
 * @since 1.63
 */
@Slf4j
public class ScrollableResultsIterator<T> implements CloseableIterator<T> {

    private final ScrollableResults<T> scrollableResults;
    private final Function<ScrollableResults<T>, T> adapter;

    private Boolean hasNext = null;
    private T next;
    private boolean closed;

    public ScrollableResultsIterator(ScrollableResults<T> r, Function<ScrollableResults<T>, T> adapter) {
        scrollableResults = r;
        this.adapter = adapter;
    }

    @Override
    public boolean hasNext() {
        findNext();
        return hasNext;

    }

    @Override
    public T next() {
        findNext();
        if (hasNext) {
            hasNext = null;
            return next;
        } else {
            throw new NoSuchElementException();
        }
    }

    protected void findNext() {
        if (hasNext == null) {
            try {
                hasNext = scrollableResults.next();
                if (hasNext) {
                    next = adapter.apply(scrollableResults);
                }
                if (!hasNext) {
                    try {
                        close();
                    } catch (Exception e) {
                        log.error(e.getMessage(), e);
                    }
                }
            } catch (RuntimeException | Error failure) {
                hasNext = false;
                next = null;
                try {
                    close();
                } catch (RuntimeException | Error closeFailure) {
                    if (failure != closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            }
        }
    }


    @Override
    public void close()  {
        if (!closed) {
            closed = true;
            this.scrollableResults.close();
        }
    }

    @Override
    public String toString() {
        return "Iterator[" + this.scrollableResults + "]";

    }
}
