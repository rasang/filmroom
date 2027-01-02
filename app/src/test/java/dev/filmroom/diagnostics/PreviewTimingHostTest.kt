package dev.filmroom.diagnostics

import org.junit.Assert.*
import org.junit.Test

class PreviewTimingHostTest {
    @Test fun monotonicOffsetsAndSingleTerminal() {
        var clock=100L
        val trace=PreviewTiming(100){clock}
        clock=164;trace.mark(PreviewTimingPoint.DEBOUNCE_END)
        clock=180;trace.mark(PreviewTimingPoint.JNI_ENTER)
        clock=190;trace.mark(PreviewTimingPoint.JNI_ENTER)
        trace.handle(false);trace.operation(42)
        val data=trace.snapshot(PreviewTimingTerminal.CANCELLED)!!
        assertEquals(64L,data.offsets[PreviewTimingPoint.DEBOUNCE_END])
        assertEquals(80L,data.offsets[PreviewTimingPoint.JNI_ENTER])
        assertEquals(42L,data.renderOperation)
        assertEquals(PreviewHandleState.WARM_HANDLE,data.handle)
        assertNull(trace.snapshot(PreviewTimingTerminal.DRAW_CALLBACK))
    }
    @Test fun adoptIsNotDisplayAndCancelledRefinementCannotEraseIt() {
        val trace=PreviewTiming(100){120}
        trace.mark(PreviewTimingPoint.ADOPTED)
        assertNull(trace.snapshot(PreviewTimingTerminal.CANCELLED))
        assertNull(trace.snapshot(PreviewTimingTerminal.STALE_GENERATION))
        assertNull(trace.snapshot(PreviewTimingTerminal.STALE_SOURCE))
        val data=trace.snapshot(PreviewTimingTerminal.DRAW_NOT_OBSERVED)!!
        assertFalse(data.offsets.containsKey(PreviewTimingPoint.NEXT_DRAW))
        assertEquals(PreviewTimingTerminal.DRAW_NOT_OBSERVED,data.terminal)
    }
    @Test fun schemaRejectsUnknownTextAndOutOfRangeValues() {
        val map=mapOf("previewTimingTerminal" to "DRAW_CALLBACK","previewTimingHandle" to "path-or-secret",
            "previewTimingJNI_ENTER" to "-1","previewTimingJNI_EXIT" to "604800001","previewTimingNEXT_DRAW" to "125",
            "uri" to "private-photo")
        val result=PreviewTimingSnapshot.parse(map)!!
        assertEquals(PreviewHandleState.UNKNOWN,result.handle)
        assertEquals(mapOf(PreviewTimingPoint.NEXT_DRAW to 125L),result.offsets)
        assertFalse(result.fields().containsKey("uri"))
        assertTrue(result.fields()["previewTimingNEXT_DRAW"] is Long)
        assertNull(PreviewTimingSnapshot.parse(mapOf("previewTimingTerminal" to "untrusted")))
    }
    @Test fun explicitReleaseKeepsOriginalOriginAndOnlyReportsMeasuredDraws() {
        for(releaseAt in listOf(70L,140L)) {
            val trace=PreviewTiming(100L){201L}
            trace.sliderReleased(releaseAt)
            trace.mark(PreviewTimingPoint.NEXT_DRAW)
            val data=trace.snapshot(PreviewTimingTerminal.DRAW_CALLBACK)!!
            assertEquals(101L,data.offsets[PreviewTimingPoint.NEXT_DRAW])
            assertEquals(201L-releaseAt,data.releaseToDrawMs)
            assertEquals(data,SafeInfo.parse(SafeInfo(previewTiming=data).fields()).previewTiming)
        }
        val trace=PreviewTiming(100L){201L}
        trace.sliderReleased(105L)
        val missing=trace.snapshot(PreviewTimingTerminal.DRAW_NOT_OBSERVED)!!
        assertNull(missing.releaseToDrawMs)
        assertFalse(missing.fields().containsKey("previewReleaseToDrawMs"))
        val injected=missing.fields().mapValues{it.value.toString()}+("previewReleaseToDrawMs" to "123")
        assertNull(PreviewTimingSnapshot.parse(injected)!!.releaseToDrawMs)
    }
    @Test fun coalescedMovesAndExactReleaseAreTimedOnlyAtTheirOwnDraw() {
        val gesture=SliderGesture()
        gesture.moved()
        val first=PreviewTiming(100L){160L}.also{it.sliderMoved(gesture)}
        repeat(3){gesture.moved()}
        first.sliderSampled()
        first.releaseBound(140L,gesture)
        first.mark(PreviewTimingPoint.NEXT_DRAW)
        val sample=first.snapshot(PreviewTimingTerminal.DRAW_CALLBACK)!!
        assertEquals(SliderFrame(gesture.id,1,SliderFramePhase.SAMPLED),sample.slider)
        assertNull(sample.releaseToDrawMs)
        val last=PreviewTiming(136L){245L}
        last.sliderMoved(gesture)
        last.releaseBound(188L,gesture)
        last.mark(PreviewTimingPoint.NEXT_DRAW)
        val release=last.snapshot(PreviewTimingTerminal.DRAW_CALLBACK)!!
        assertEquals(SliderFrame(gesture.id,4,SliderFramePhase.RELEASE,85L),release.slider)
        assertEquals(57L,release.releaseToDrawMs)
        assertEquals(release,SafeInfo.parse(SafeInfo(previewTiming=release).fields()).previewTiming)
        val injected=release.fields().mapValues{it.value.toString()}+("previewSliderPhase" to "/private/input")
        assertNull(PreviewTimingSnapshot.parse(injected)!!.slider)
        val foreign=PreviewTiming(100L){160L}
        foreign.sliderMoved(gesture)
        foreign.releaseBound(150L,SliderGesture().apply{moved()})
        assertNull(foreign.snapshot(PreviewTimingTerminal.CANCELLED)!!.releaseToDrawMs)
    }

    @Test fun dragRateGateKeepsTwoTerminalSlotsWithoutIncreasingTheCap() {
        val gate=PreviewDiagnosticRateGate()
        repeat(6){assertEquals(0L,gate.accept(100L,dragging=true))}
        repeat(3){assertNull(gate.accept(101L,dragging=true))}
        assertEquals(3L,gate.accept(150L))
        assertEquals(0L,gate.accept(300L))
        assertNull(gate.accept(400L))
        assertEquals(1L,gate.accept(1100L))
    }
    @Test fun safeInfoRoundTripsTypedTiming() {
        val data=PreviewTimingSnapshot(mapOf(PreviewTimingPoint.JNI_EXIT to 123),PreviewTimingTerminal.DRAW_CALLBACK,PreviewHandleState.COLD_HANDLE,9)
        val info=SafeInfo(previewTiming=data)
        assertEquals(data,SafeInfo.parse(info.fields()).previewTiming)
    }
}
