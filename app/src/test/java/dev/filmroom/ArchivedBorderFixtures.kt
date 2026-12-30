package dev.filmroom

import dev.filmroom.border.*
import java.io.File

// These tests exercise the historical atlas pixels. They remain source
// fixtures even though production packages now use independent templates.
internal fun archivalBorderFixture(path:String)=
    listOf(File("src/main/assets"),File("app/src/main/assets"))
        .map{File(it,path)}.first{it.isFile}.inputStream()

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
