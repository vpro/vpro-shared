package nl.vpro.logging.mdc;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static nl.vpro.logging.mdc.MDCConstants.*;
import static org.assertj.core.api.Assertions.assertThat;

class MDCConstantsTest {

    @AfterEach
    void clear() {
        MDC.clear();
    }

    @Test
    void onBehalfOfWithoutCurrentUser() {
        onBehalfOf("bob");
        assertThat(MDC.get(ON_BEHALF_OF)).isEqualTo("bob");
    }

    @Test
    void onBehalfOfWithCurrentUser() {
        MDC.put(USER_NAME, "alice");
        onBehalfOf("bob");
        assertThat(MDC.get(ON_BEHALF_OF)).isEqualTo("bob:alice");
    }
}
