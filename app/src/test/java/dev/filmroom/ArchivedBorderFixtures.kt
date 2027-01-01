package dev.filmroom

import dev.filmroom.border.*
import java.io.File

// These tests exercise the historical atlas pixels. They remain source
// fixtures even though production packages now use independent templates.
internal fun archivalBorderSource(path:String)=
    listOf(File("src/main/assets"),File("app/src/main/assets"))
        .map{File(it,path)}.first{it.exists()}

internal fun archivalBorderFixture(path:String)=archivalBorderSource(path).inputStream()

/** Tests that explicitly enable an archived film border use this source.
 * Preserve production snapshots, admission, hashes,
 * cancellation and compositing. Independent templates still use the APK. */
internal class ArchivedToolbarBorders(
    private val memory: () -> dev.filmroom.engine.NativeMemorySnapshot = {
        dev.filmroom.engine.NativeMemorySnapshot(4L * 1024 * 1024 * 1024, 128L * 1024 * 1024, false)
    },
) :
    BorderProvider by BorderCatalog,AutoCloseable {
    private val fixed=lazy {
        LazyBorderRegistry(
            CandidateBorderDefinitions.definitions + CandidateBorderDefinitions.legacyDefinitions +
                DirectBorderDefinitions.definitions + BwBorderDefinitions.definitions +
                BwBorderDefinitions.legacyDefinitions + Reviewed135Definitions.definitions +
                SpektraLab135Definitions.definitions + Cinema35Definitions.definitions + Cinema8Definitions.definitions,
            CandidateBorderDefinitions.profiles + BwBorderDefinitions.profiles + Reviewed135Definitions.profiles +
                SpektraLab135Definitions.profiles + Cinema35Definitions.profiles + Cinema8Definitions.profiles
        ) { definition,checkActive ->
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
            BorderMemoryAdmission.withBudget(BorderMemoryAdmission.DECODE_ESTIMATE_BYTES,memory) {
                StraightAlphaBorderLoader.load(definition.spec,{archivalBorderFixture(definition.assetPath)},checkActive)
            }
        }
    }
    private fun clearFixed(){if(fixed.isInitialized())fixed.value.clearCache()}
    fun clearCache() {
        clearFixed()
        BorderCatalog.clearCache()
    }
    override fun close()=clearFixed()
    override fun resolve(snapshot:BorderSnapshot)=resolve(snapshot) {}
    override fun resolve(snapshot:BorderSnapshot,checkActive:()->Unit):BorderRaster {
        if(snapshot.geometryVersion in 2..4 && fixed.value.available(snapshot.stock)) {
            IndependentBorderArtwork.clearCache()
            MediumStripProvider.clearCache()
            BorderCatalog.verifySnapshot(snapshot)
            return fixed.value.resolve(snapshot,checkActive)
        }
        clearFixed()
        if(snapshot.geometryVersion==5)return BorderMemoryAdmission.withBudget(BorderMemoryAdmission.DECODE_ESTIMATE_BYTES,memory) {
            Archived120.resolve(snapshot,checkActive)
        }
        return BorderCatalog.resolve(snapshot,checkActive)
    }
}

// Keep the real frozen 120 snapshot validation, strip decoder, file hashes,
// cancellation checks and compositor. Only the retired artwork source differs.
internal object Archived120 : BorderProvider by BorderCatalog {
    override fun resolve(snapshot:BorderSnapshot)=resolve(snapshot) {}
    override fun resolve(snapshot:BorderSnapshot,checkActive:()->Unit):BorderRaster {
        check(snapshot.geometryVersion==5)
        BorderCatalog.verifySnapshot(snapshot)
        return MediumStripProvider.resolve(snapshot,::archivalBorderFixture,checkActive)
    }
}
