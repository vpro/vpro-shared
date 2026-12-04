package nl.vpro.elasticsearch;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListSet;

import org.meeuw.collections.CountedIterator;
import org.meeuw.functional.Optionals;

/**
 * @author Michiel Meeuwissen
 */
public interface ElasticSearchIteratorInterface<T> extends CountedIterator<T>, ElasticSearchIteratorMXBean {

    Set<String> SCROLL_IDS = new ConcurrentSkipListSet<>();

    static Set<String> getScrollIds() {
        return Collections.unmodifiableSet(SCROLL_IDS);
    }

    Optional<TotalRelation> getSizeQualifier();

    enum TotalRelation {
        EQUAL_TO,
        GREATER_THAN_OR_EQUAL_TO
    }

    Instant getStart();

    @Override
    Long getCount();

    default Optional<Instant> getETA() {
        Long count = getCount();
        if (count != null && count != 0) {
            Instant start = getStart();
            OptionalLong ts = getTotalSize();
            if (ts.isPresent()) {
                Duration duration = Duration.between(start, Instant.now());
                Duration estimatedTotalDuration = Duration.ofNanos((long) (duration.toNanos() * ((double) ts.getAsLong() / getCount())));
                return Optional.of(start.plus(estimatedTotalDuration));
            }
        }
        return Optional.empty();
    }

    // Override for JMX
    @Override
    default Date getStartDate() {
        Instant start = getStart();
        return start == null ? null : Date.from(start);
    }

    @Override
    default Date getETADate() {
        return getETA().map(Date::from).orElse(null);
    }

    @Override
    default Long getETASeconds() {
        return getETA().map(i -> (i.toEpochMilli() - getStart().toEpochMilli()) / 1000).orElse(null);
    }

    @Override
    default Long getTotalSizeLong() {
        return Optionals.orElse(getTotalSize(), null);
    }
    @Override
    default double getSpeed() {
        throw new UnsupportedOperationException();
    }

}
