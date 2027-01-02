package dev.filmroom.export
import dev.filmroom.diagnostics.*
import org.junit.Assert.*
import org.junit.Test
class NegativePreviewDiagnosticsHostTest {
    @Test fun cleanupCannotEraseCapturedDetailsOrCreditTheNextAttempt() {
        val dir=java.nio.file.Files.createTempDirectory("negative-observation").toFile()
        try {
            val attempt=java.util.UUID.randomUUID().toString()
            val marker=dir.resolve("scan-preview-attempt")
            marker.writeText(attempt)
            val early=dir.resolve("negative-preview-early-$attempt.status")
            val exact=dir.resolve("negative-preview-$attempt.status")
            early.writeText("skipped_grid")
            exact.writeText("skipped_budget")
            val saved=checkNotNull(NegativeObservation.capture(dir,attempt))
            assertFalse(saved.ready)
            assertNull(NegativeObservation.capture(dir,attempt) {
                early.delete()
                exact.delete()
                marker.writeText(java.util.UUID.randomUUID().toString())
                true
            })
            assertEquals(listOf("skipped_grid","skipped_budget"),saved.statuses)
            assertNull(NegativeObservation.capture(dir,attempt))
        } finally {dir.deleteRecursively()}
    }
    @Test fun separateSkipReasonsAndDrawnFramesRoundTripWithoutAttemptTokens() {
        for(reason in listOf("skipped_budget","skipped_busy","skipped_grid","skipped_disk","skipped_kernel")) {
            val status=checkNotNull(NegativeProducerStatus.fromFile(reason))
            assertEquals(NegativePreviewOutcome.BUDGET_SKIP,NegativePreviewTerminalGate.resolve(false,listOf(reason,null),true))
            assertNull(NegativePreviewTerminalGate.resolve(false,listOf(reason,"pending"),true))
            for(frame in NegativeFrame.entries) {
                val details=NegativePreviewDetails(status,NegativeProducerStatus.SKIPPED_BUDGET,frame)
                val fields=SafeInfo(negativePreviewDetails=details,exportAttempt=7).fields()
                assertEquals(details,SafeInfo.parse(fields).negativePreviewDetails)
                assertEquals("7",fields["exportAttempt"])
            }
        }
        assertNull(SafeInfo.parse(mapOf("negativePreviewEarly" to "/private/photo",
            "negativePreviewExact" to "skipped_foo","negativePreviewDrawn" to "content://photo")).negativePreviewDetails)
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf("skipped_foo"),true))
    }
    @Test fun omittedFilmIsAnExplicitNonFailureTerminal() {
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf("not_applicable","not_applicable"),false))
        assertEquals(NegativePreviewOutcome.NOT_APPLICABLE,NegativePreviewTerminalGate.resolve(false,listOf("not_applicable","not_applicable"),true))
        assertEquals(NegativePreviewOutcome.FAILURE,NegativePreviewTerminalGate.resolve(false,listOf("not_applicable","failed"),true))
    }
    @Test fun earlyFailureCannotPreemptExactSuccess() {
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf("failed",null),false))
        assertEquals(NegativePreviewOutcome.SUCCESS,NegativePreviewTerminalGate.resolve(true,listOf("failed","ready"),false))
    }
    @Test fun terminalClassificationAndPendingUnknown() {
        assertEquals(NegativePreviewOutcome.BUDGET_SKIP,NegativePreviewTerminalGate.resolve(false,listOf("skipped_budget",null),true))
        assertEquals(NegativePreviewOutcome.FAILURE,NegativePreviewTerminalGate.resolve(false,listOf("failed","skipped_budget"),true))
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf("pending","failed"),true))
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf(null,null),true))
        assertNull(NegativePreviewTerminalGate.resolve(false,listOf("unavailable"),true))
        assertEquals(NegativePreviewOutcome.CANCELLED,NegativePreviewTerminalGate.resolve(false,listOf("pending"),false,true))
    }
    @Test fun oneTerminalAcrossPollAndCancel() {
        val gate=NegativePreviewTerminalGate()
        assertEquals(NegativePreviewOutcome.SUCCESS,gate.claim(NegativePreviewOutcome.SUCCESS))
        assertNull(gate.claim(NegativePreviewOutcome.CANCELLED))
        assertNull(gate.claim(NegativePreviewOutcome.SUCCESS))
    }
    @Test fun safeEnumRoundtripAndRejectFreeText() {
        for(value in NegativePreviewOutcome.entries)assertEquals(value,SafeInfo.parse(SafeInfo(negativePreviewOutcome=value).fields()).negativePreviewOutcome)
        assertNull(SafeInfo.parse(mapOf("negativePreviewOutcome" to "/private/photo")).negativePreviewOutcome)
    }
}
