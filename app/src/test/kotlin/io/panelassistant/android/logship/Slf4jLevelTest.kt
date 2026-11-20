package io.panelassistant.android.logship

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.slf4j.LoggerFactory

/** slf4j-simple prints every enabled line to System.err, which Android logs at W, so a library's INFO
 *  line looked like a warning in the panel log. The packaged simplelogger.properties keeps WARN and up. */
class Slf4jLevelTest {
    @Test fun libraryInfoIsDroppedAndWarningsStayVisible() {
        val logger = LoggerFactory.getLogger("io.ktor.client.HttpClient")
        assertFalse(logger.isInfoEnabled)
        assertTrue(logger.isWarnEnabled)
    }
}
