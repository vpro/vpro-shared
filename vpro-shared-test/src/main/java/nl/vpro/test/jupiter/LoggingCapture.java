package nl.vpro.test.jupiter;

import java.lang.annotation.*;

import org.junit.jupiter.api.extension.ExtendWith;

import nl.vpro.logging.log4j2.CaptureListFromLogger;
import nl.vpro.logging.simple.Level;

/**
 * Captures log events for injection as a {@link CaptureListFromLogger} test parameter without asserting on them.
 */
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@ExtendWith(LoggingAssertExtension.class)
public @interface LoggingCapture {

    /**
     * The minimum level of events captured for inspection.
     */
    Level level() default Level.TRACE;

    /**
     * Whether only logging from the thread executing the test must be considered.
     */
    boolean currentThreadOnly() default true;
}
