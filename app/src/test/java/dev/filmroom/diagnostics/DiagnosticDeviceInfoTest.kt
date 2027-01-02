package dev.filmroom.diagnostics

import android.os.Build
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class DiagnosticDeviceInfoTest {
    @Test fun runtimeStatusTracksChangesAndPriorEventsRetainTheirOwnSample() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        val power=context.getSystemService(android.os.PowerManager::class.java)!!
        val shadow=org.robolectric.Shadows.shadowOf(power)
        shadow.setCurrentThermalStatus(android.os.PowerManager.THERMAL_STATUS_LIGHT)
        DiagnosticRuntime.observe(context)
        val first=DiagnosticRuntime.stamp(SafeInfo())
        assertEquals("1",first.fields()["thermalStatus"])
        shadow.setCurrentThermalStatus(android.os.PowerManager.THERMAL_STATUS_SEVERE)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("3",DiagnosticRuntime.stamp(SafeInfo()).fields()["thermalStatus"])
        assertEquals("1",SafeInfo.parse(first.fields()).fields()["thermalStatus"])
        shadow.setCurrentThermalStatus(android.os.PowerManager.THERMAL_STATUS_NONE)
    }
    @Test fun capturesOnlyPublicProductAndOsLabels() {
        assertEquals(DiagnosticDeviceInfo.from(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.VERSION.RELEASE), DiagnosticDeviceInfo.capture())
        assertEquals(setOf("manufacturer", "brand", "model", "androidRelease"), DiagnosticDeviceInfo::class.java.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
    }
    @Test fun boundsLabelsAndRemovesControlCharacters() {
        val info=DiagnosticDeviceInfo.from(null, " \n", "P\nD\r\u001b\u202e2405", "x".repeat(10000))
        assertEquals("unknown",info.manufacturer); assertEquals("unknown",info.brand)
        assertEquals("PD2405",info.model); assertEquals(128,info.androidRelease.length)
        assertFalse(info.text().contains('\n'))
    }
    @Test fun historicalWriterRevisionAndThermalStatusSurviveWithoutRetaggingOlderRuns() {
        val fields=mapOf("gitSha" to "abcd0123","thermalStatus" to "4")
        assertEquals(fields,SafeInfo.parse(fields).fields())
        assertEquals(4,SafeInfo.parse(fields).typedFields()["thermalStatus"])
        assertTrue(SafeInfo.parse(emptyMap()).fields().isEmpty())
        for(invalid in listOf("-1","7","3.0","none","NaN"))
            assertFalse(SafeInfo.parse(fields+("thermalStatus" to invalid)).fields().containsKey("thermalStatus"))
        for(invalid in listOf("/tmp/log","abcd0123\\n","abcdefg1","p@ssw0rd","abcdef0123"))
            assertFalse(SafeInfo.parse(fields+("gitSha" to invalid)).fields().containsKey("gitSha"))
        val snapshot=DiagnosticSnapshot(5,1000,10,emptyList(),emptyList(),0,false,true)
        val sha=dev.filmroom.BuildConfig.GIT_SHA
        assertTrue(sha.isEmpty() || sha.matches(Regex("[0-9a-f]{8}")))
        assertEquals(sha,JSONObject(ChineseDiagnostics.json(snapshot,DiagnosticMetadata())).optString("gitSha",""))
    }
    @Test fun exportsDeviceInTextAndEscapedJsonWithApiVersion() {
        val info=DiagnosticDeviceInfo.from("vivo", "iQOO", "PD\"2405\\", "15")
        val meta=DiagnosticMetadata(androidApi=35,device=info)
        val snapshot=DiagnosticSnapshot(5,1000,10,emptyList(),emptyList(),0,false,true)
        val parsed=JSONObject(ChineseDiagnostics.json(snapshot,meta))
        assertEquals("vivo",parsed.getString("deviceManufacturer"));assertEquals("iQOO",parsed.getString("deviceBrand"))
        assertEquals(info.model,parsed.getString("deviceModel"));assertEquals("15",parsed.getString("androidRelease"))
        assertEquals(35,parsed.getInt("androidApi"));assertTrue(meta.text().contains(info.text()))
        val dir=kotlin.io.path.createTempDirectory().toFile()
        try {
            val archive=DiagnosticArchive.write(dir,snapshot,meta).file.readText()
            assertTrue(archive.contains(info.text()))
            DiagnosticRuntime.buildSha?.let { sha ->
                assertEquals(sha,parsed.getString("gitSha"))
                assertTrue(archive.contains("gitSha=$sha\n"))
            }
        }
        finally { dir.deleteRecursively() }
    }
}
