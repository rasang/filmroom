package dev.filmroom.diagnostics

import org.junit.Assert.*
import org.junit.Test

class PhotoRelinkDiagnosticInfoTest {
    private val sample = PhotoRelinkDiagnosticInfo(
        RelinkTarget.OUTPUT, RelinkReason.SIZE_MISMATCH, correlationId = 42, viewfinder = true,
        uriValid = true, grant = OriginalPhotoGrant.ALREADY_PERSISTED, persistedRead = true,
        nameMatches = true, expectedWidth = 8192, expectedHeight = 6144,
        actualWidth = 4096, actualHeight = 3072, decodedWidth = 3072, decodedHeight = 4096,
    )

    @Test fun relinkReasonsRoundTripAndUnobservedChecksStayAbsent() {
        for (target in RelinkTarget.entries) for (reason in RelinkReason.entries) {
            val safe = SafeInfo(photoRelink = sample.copy(target = target, reason = reason))
            assertEquals(safe, SafeInfo.parse(safe.fields()))
        }
        val failed = SafeInfo(photoRelink = PhotoRelinkDiagnosticInfo(
            RelinkTarget.OUTPUT, RelinkReason.NAME_MISMATCH, nameMatches = false))
        assertEquals(false, failed.typedFields()["relinkNameMatches"])
        assertFalse(failed.fields().containsKey("relinkActualWidth"))
        assertNull(SafeInfo.parse(mapOf("width" to "640")).photoRelink)
    }

    @Test fun reportKeepsComparisonAndBothMeasurementsAfterReload() {
        val event = DiagnosticEvent(1000, 10, "a".repeat(32), 1, 1, Operation.IMPORT, Stage.END,
            Outcome.FAILED, info = SafeInfo(photoRelink = sample))
        val restored = requireNotNull(DiagnosticEvent.parse(event.line()))
        assertEquals(event, restored)
        val snapshot = DiagnosticSnapshot(5, 1000, 10, listOf(restored), listOf(1000L), 0, false, true)
        val json = ChineseDiagnostics.json(snapshot, DiagnosticMetadata())
        assertTrue(json.contains("\"relinkReason\":\"SIZE_MISMATCH\""))
        assertTrue(json.contains("\"relinkNameMatches\":true"))
        assertTrue(json.contains("\"relinkExpectedWidth\":8192"))
        assertTrue(json.contains("\"relinkActualWidth\":4096"))
        assertTrue(json.contains("\"relinkDecodedWidth\":3072"))
    }

    @Test fun rejectsUntrustedStringsAndInvalidMeasurements() {
        val secret = "content://private/album/secret.jpg"
        val fields = SafeInfo.parse(mapOf(
            "relinkTarget" to "OUTPUT", "relinkReason" to secret, "relinkGrant" to secret,
            "relinkViewfinder" to secret, "relinkNameMatches" to secret, "relinkUriValid" to secret,
            "relinkPersistedRead" to "1", "relinkCorrelationId" to "0", "relinkExpectedWidth" to "-1",
            "relinkActualHeight" to "1000001", "relinkDecodedHeight" to secret,
            "relinkUri" to secret, "relinkName" to secret, "relinkException" to secret,
        )).fields()
        assertEquals(mapOf("relinkTarget" to "OUTPUT", "relinkReason" to "UNKNOWN"), fields)
        assertNull(PhotoRelinkDiagnosticInfo.parse(mapOf("relinkTarget" to secret)))
        val bad = sample.copy(expectedWidth = 0, actualHeight = Int.MAX_VALUE, decodedWidth = -1, correlationId = -1)
        assertTrue(bad.fields().keys.intersect(setOf("relinkExpectedWidth", "relinkActualHeight",
            "relinkDecodedWidth", "relinkCorrelationId")).isEmpty())
    }
}
