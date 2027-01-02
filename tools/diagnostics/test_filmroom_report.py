from pathlib import Path
import tempfile
import unittest

from filmroom_report import COUNTERS, WAITS, assess, distribution, load, summarise, validate


def event(seq, operation, op_id, stage, **info):
    e = dict(runId="private-id", sequence=seq, elapsedMs=seq * 10,
             operation=operation, operationId=op_id, stage=stage, info=info)
    if stage == "END":
        e["outcome"] = "SUCCESS"
    return e


def example():
    return {"events": [
        event(1, "EXPORT_ATTEMPT", 1, "START"),
        event(2, "EXPORT_PLAN", 2, "START"),
        event(3, "EXPORT_RENDER", 3, "START", film="test"),
        event(4, "EXPORT_RENDER", 3, "NATIVE_EXIT", gpuBatches=17,
              exportIoTailMs=6, exportReadWorkerMs=75, exportMapFillMs=40,
              exportReadbackCopyMs=20, exportQueueCapacityMs=1,
              **dict.fromkeys(WAITS, 1), **dict(zip(COUNTERS, [2, 11, 4]))),
        event(5, "EXPORT_ENCODE", 4, "START", encodedPayloadCacheHit=False),
        event(6, "EXPORT_ENCODE", 4, "MEDIA_COMMITTED"),
        event(7, "EXPORT_ATTEMPT", 1, "END", exportClickToMediaMs=58)
    ]}


class ReportTest(unittest.TestCase):
    def test_embedded_and_plain_json(self):
        with tempfile.TemporaryDirectory() as root:
            p = Path(root) / "log.txt"
            p.write_text('header\n{"events":[]}\nfooter')
            self.assertEqual(load(p)["events"], [])
            p.write_text('{\n "events": []\n}')
            self.assertEqual(load(p)["events"], [])
            p.write_text('not a report')
            with self.assertRaises(ValueError):
                load(p)

    def test_clocks_and_overlapping_workers_are_distinct(self):
        result = summarise([example(), example()])
        self.assertEqual(result["warnings"], [])
        self.assertEqual(result["excluded"], {"duplicate_snapshot": 1})
        self.assertNotIn("private-id", str(result))
        values = result["rows"][0]["metrics"]
        self.assertEqual((values["planToMediaMs"], values["exportClickToMediaMs"]), (40, 58))
        self.assertEqual(values["exportIoTailMs"], 6)
        self.assertEqual(values["exportReadWorkerMs"], 75)

    def test_payload_hits_and_interleaved_exports_do_not_count(self):
        doc = example()
        doc["events"][4]["info"]["encodedPayloadCacheHit"] = True
        self.assertEqual(summarise([doc])["rows"], [])
        doc = example()
        doc["events"].insert(3, event(3.5, "EXPORT_RENDER", 99, "START"))
        self.assertEqual(summarise([doc])["rows"], [])

    def test_bad_totals_never_enter_statistics(self):
        doc = example()
        doc["events"][3]["info"].update(gpuBatches=18, exportIoTailMs=7, exportQueueCapacityMs=5)
        result = summarise([doc])
        self.assertEqual(result["statistics"], [])
        self.assertCountEqual([w[-1] for w in result["warnings"]],
                              ["submit_total", "wait_total", "queue_wait"])
        self.assertCountEqual(list(validate(dict(gpuBindRequests=100, gpuBindHits=70,
            gpuBindUncacheable=8, gpuBindMisses=21, gpuBindHitPct=75))), ["bind_total", "bind_percentage"])

    def test_draw_without_open_and_cancelled_viewport(self):
        doc = {"events": [
            event(1, "PREVIEW_PRESENTATION", 1, "START", detailKind="VIEWPORT",
                  detailTerminal="RETIRED", detailRequestToCenterMs=99),
            event(2, "PREVIEW_PRESENTATION", 2, "START", detailKind="OPEN",
                  detailAttempt=1, film="explicit", detailNativeCAMERA_FIELD_HITS=0),
            event(3, "PREVIEW_PRESENTATION", 3, "START", detailKind="VIEWPORT", detailContext=1,
                  detailTerminal="DRAW_CALLBACK", detailRequestToCompleteMs=40,
                  detailTimingFIRST_DRAW=30, detailRequestWaitMs=10),
        ]}
        result = summarise([doc])
        self.assertEqual(result["rows"][0]["group"]["film"], "explicit")
        self.assertEqual(result["excluded"]["incomplete_viewport"], 1)
        self.assertEqual(result["warnings"], [])

    def test_later_pan_uses_its_own_release_clock(self):
        viewport = dict(detailKind="VIEWPORT", detailContext=1, detailTerminal="DRAW_CALLBACK",
                        detailTimingFIRST_DRAW=52, detailUpWaitMs=30)
        doc = {"events": [
            event(1, "PREVIEW_PRESENTATION", 1, "START", detailKind="OPEN",
                  detailAttempt=1, film="test", detailNativeGLOBAL_FIELDS_MS=9),
            event(2, "PREVIEW_PRESENTATION", 2, "START", **viewport,
                  detailEntry="DIRECT", detailRequestToCompleteMs=112, detailUpToCompleteMs=82),
            event(3, "PREVIEW_PRESENTATION", 3, "START", **viewport,
                  detailPan=True, detailUpToCompleteMs=82),
            event(4, "PREVIEW_PRESENTATION", 4, "START", **viewport,
                  detailPan=True, detailUpToCompleteMs=80),
            event(5, "PREVIEW_PRESENTATION", 5, "START", **viewport, detailPan=True),
        ]}
        result = summarise([doc])
        self.assertEqual(len(result["statistics"]), 2)
        pan = result["rows"][1]
        self.assertTrue(pan["group"]["detailPan"])
        self.assertEqual(pan["group"]["film"], "test")
        self.assertNotIn("detailNativeGLOBAL_FIELDS_MS", pan["metrics"])
        self.assertNotIn("detailRequestToCompleteMs", pan["metrics"])
        self.assertEqual(pan["metrics"]["detailUpToCompleteMs"], 82)
        self.assertEqual(result["excluded"]["incomplete_viewport"], 1)
        self.assertEqual([w[-1] for w in result["warnings"]], ["detail_up_total"])

    def test_no_phone_claim_from_one_sample_or_an_unmarked_build(self):
        report = example()
        report["gitSha"] = "new"
        self.assertEqual(summarise([report])["rows"][0]["group"]["gitSha"], "unknown")
        g = dict(deviceModel="PKJ110", width=6144, height=8192, importDecodedRawFormat="DNG")
        for samples, result in [([800], "insufficient_samples"), ([800] * 5, "met"), ([910] * 5, "missed")]:
            limits = assess("import", g, {"durationMs": distribution(samples)})
            self.assertEqual(limits["durationMs"]["status"], result)
        self.assertEqual(assess("import", dict(g, width=1024), {}), {})
        self.assertEqual(assess("import", dict(g, deviceModel="other"), {}), {})

    def test_whole_frame_draw_is_independent_of_render_operation_id(self):
        doc = {"events": [
            event(1, "PREVIEW_RENDER", 1, "START", film="last"),
            event(2, "PREVIEW_RENDER", 1, "END"),
            event(3, "PREVIEW_PRESENTATION", 2, "START", detailKind="WHOLE_FRAME",
                  detailTerminal="DRAW_CALLBACK", detailTimingFIRST_DRAW=908,
                  detailGridWidth=2304, detailGridHeight=3072),
            event(4, "PREVIEW_PRESENTATION", 3, "START", detailKind="WHOLE_FRAME",
                  film="explicit", detailTerminal="DRAW_CALLBACK", detailTimingFIRST_DRAW=467),
        ]}
        result = summarise([doc])
        self.assertEqual(result["excluded"], {})
        _, old, new = result["rows"]
        self.assertEqual(old["kind"], "wholeFrameDraw")
        self.assertTrue(old["group"]["recipeInferred"])
        self.assertEqual(old["group"]["height"], 3072)
        self.assertEqual(new["group"]["film"], "explicit")
        self.assertEqual(new["metrics"]["detailTimingFIRST_DRAW"], 467)

    def test_original_target_requires_explicit_recipe_and_original_grid(self):
        doc = {"deviceModel": "PKJ110", "events": [
            event(1, "PREVIEW_PRESENTATION", 1, "START", detailKind="OPEN",
                  detailAttempt=1, film="cinestill_800t", detailNativeCAMERA_FIELD_HITS=0,
                  filmFormatMm=35, outputRoute="print", diffusionFilter="black_pro_mist",
                  diffusionStrength=0.5, detailGridWidth=6144, detailGridHeight=8192),
            event(2, "PREVIEW_PRESENTATION", 2, "START", detailKind="VIEWPORT",
                  detailContext=1, detailEntry="DIRECT", detailActualBackend="WGPU",
                  detailCpuFallback=False, detailTerminal="DRAW_CALLBACK", detailRequestToCompleteMs=800),
        ]}
        summary = summarise([doc])["statistics"][0]
        self.assertEqual(summary["targets"]["detailRequestToCenterMs"]["limit"], 350)
        for change in [dict(width=4096), dict(recipeInferred=True), dict(outputRoute="direct")]:
            self.assertEqual(assess("detail", dict(summary["group"], **change), {}), {})

    def test_joins_slider_draw_across_overlapping_windows_in_both_orders(self):
        start = event(1, "PREVIEW_RENDER", 1, "START", film="first", previewKind="QUICK")
        end = event(2, "PREVIEW_RENDER", 1, "END", durationMs=110)
        draw = event(3, "PREVIEW_PRESENTATION", 2, "START", previewTimingOperation=1,
                     previewTimingNEXT_DRAW=134, previewSliderPhase="RELEASE",
                     previewSliderFrameIntervalMs=33, previewReleaseToDrawMs=42)
        a = dict(snapshotUtcMs=500, events=[start, end])
        b = dict(snapshotUtcMs=700, events=[dict(end, windowUtcMs=701), draw])
        for reports in ([a, b], [b, a]):
            result = summarise(reports)
            self.assertEqual(result["excluded"], {"duplicate_snapshot": 1})
            self.assertEqual(len(result["rows"]), 1)
            row = result["rows"][0]
            self.assertEqual(row["group"]["previewSliderPhase"], "RELEASE")
            self.assertEqual(row["metrics"], dict(renderMs=110, previewTimingNEXT_DRAW=134,
                                                   previewSliderFrameIntervalMs=33, previewReleaseToDrawMs=42))

    def test_conflicting_snapshots_are_not_counted(self):
        a, b = example(), example()
        b["events"][-1]["info"]["exportClickToMediaMs"] += 1
        result = summarise([a, b])
        self.assertEqual(result["statistics"], [])
        self.assertEqual(result["warnings"], [[2, 7, "conflicting_event"]])

    def test_prewarm_is_a_snapshot_and_opening_timings_survive_zero_viewport_values(self):
        doc = dict(events=[
            event(1, "PREVIEW_PRESENTATION", 1, "START", detailKind="OPEN", detailAttempt=1,
                  prewarmAttempts=2, detailNativeGLOBAL_FIELDS_MS=94, detailNativePROOF_TILE_MS=122),
            event(2, "PREVIEW_PRESENTATION", 2, "START", detailKind="VIEWPORT", detailContext=1,
                  detailTerminal="DRAW_CALLBACK", detailRequestToCompleteMs=800,
                  detailNativeGLOBAL_FIELDS_MS=0, detailNativePROOF_TILE_MS=0, prewarmAttempts=3),
            event(3, "PREVIEW_PRESENTATION", 3, "START", detailKind="OPEN", detailAttempt=1,
                  detailNativeGLOBAL_FIELDS_MS=7),
        ])
        result = summarise([doc])
        self.assertEqual(result["prewarm"][0]["metrics"], {"prewarmAttempts": 3})
        v = result["rows"][0]["metrics"]
        self.assertEqual(v["detailNativeGLOBAL_FIELDS_MS"], 94)
        self.assertEqual(v["detailNativePROOF_TILE_MS"], 122)
        self.assertEqual(v["viewportNativeGLOBAL_FIELDS_MS"], 0)
        self.assertEqual(v["viewportNativePROOF_TILE_MS"], 0)

    def test_export_and_zoom_cannot_mask_a_quick_prewarm(self):
        doc = dict(events=[
            event(1, "PREVIEW_RENDER", 1, "START", previewKind="QUICK"),
            event(2, "PREVIEW_RENDER", 1, "NATIVE_EXIT", prewarmAttempts=2, prewarmUsed=1,
                  prewarmPublished=2, prewarmFirstImport="PUBLISHED", prewarmLastMiss="BUSY"),
            event(3, "PREVIEW_RENDER", 2, "START", prewarmUsed=0),
            event(4, "EXPORT_RENDER", 1, "START", prewarmAttempts=4, prewarmSkipped=1),
        ])
        scopes = {row["scope"]: row for row in summarise([doc])["prewarm"]}
        self.assertEqual(scopes["PROCESS"]["metrics"]["prewarmAttempts"], 4)
        self.assertEqual(scopes["QUICK"]["metrics"], dict(prewarmUsed=1, prewarmPublished=2))
        self.assertEqual(scopes["WHOLE_FRAME"]["metrics"]["prewarmUsed"], 0)
        self.assertEqual(scopes["OUTCOMES"]["results"]["prewarmLastMiss"], "BUSY")
        self.assertEqual(scopes["OUTCOMES"]["sequence"], 2)

    def test_cached_draw_without_render_and_distinct_science_cache_timings(self):
        doc = dict(events=[
            event(1, "PREVIEW_RENDER", 1, "START", film="film", height=2048),
            event(2, "PREVIEW_RENDER", 1, "END", durationMs=300,
                  gpuStage="tiled-chain", previewScienceCacheHit=False),
            event(3, "PREVIEW_RENDER", 2, "START", film="film", height=2048),
            event(4, "PREVIEW_RENDER", 2, "END", durationMs=60,
                  gpuStage="refined-linear-cache", previewScienceCacheHit=True),
            event(5, "PREVIEW_PRESENTATION", 3, "START", previewKind="CACHED"),
            event(6, "PREVIEW_PRESENTATION", 4, "START", previewKind="CACHED",
                  previewTimingTerminal="DRAW_CALLBACK", previewTimingHandle="CACHED",
                  previewSliderPhase="RELEASE", previewTimingNEXT_DRAW=123,
                  previewReleaseToDrawMs=75, previewSliderFrameIntervalMs=99),
        ])
        result = summarise([doc])
        self.assertEqual(result["excluded"], {})
        first, hit, cached = result["statistics"]
        self.assertEqual(first["metrics"]["renderMs"]["median"], 300)
        self.assertEqual(hit["metrics"]["renderMs"]["median"], 60)
        self.assertTrue(hit["group"]["previewScienceCacheHit"])
        self.assertEqual(cached["group"]["previewKind"], "CACHED")
        self.assertNotIn("film", cached["group"])
        self.assertNotIn("renderMs", cached["metrics"])
        self.assertEqual(cached["metrics"]["previewReleaseToDrawMs"]["median"], 75)

    def test_thresholds_and_tail(self):
        self.assertFalse(distribution([1])["enoughForMedian"])
        self.assertTrue(distribution(range(5))["enoughForMedian"])
        self.assertNotIn("p95", distribution(range(19)))
        d = distribution(range(1, 21))
        self.assertEqual((d["median"], d["p95"], d["worst"]), (10.5, 19, 20))
        self.assertEqual(distribution([80, 90], True)["worst"], 80)


if __name__ == "__main__":
    unittest.main()
