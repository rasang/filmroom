#!/usr/bin/env python3
"""Summarise exported Filmroom diagnostics locally. Requires only Python 3.10+.

Usage: python3 tools/diagnostics/filmroom_report.py reports/*.txt > summary.json
Provide separate recordings made with the same source, edits and device. Only
complete, unambiguous operations contribute to latency statistics. Observed
times overlap; never add worker, GPU or I/O counters to click-to-media time.
"""
import argparse
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import statistics

RECIPE = ("film paper filmFormatMm outputRoute diffusionFilter diffusionStrength "
          "printDiffusionFilter printDiffusionStrength grain autoExposure metering "
          "filmExposure printExposureEv outputColorSpace brightness contrast warmth saturation "
          "diffusionSize halation halationSize scanBlur lensBlurUm grainSize").split()
COUNTERS = ("gpuPrepassSubmits gpuPrefixSubmits gpuSuffixSubmits gpuCameraJoined "
            "gpuCameraBudgetRejected gpuCameraOtherRejected gpuUploadAllocated "
            "gpuUploadReused gpuDeferredTiles gpuQueueStalls").split()
WAITS = ["exportWait" + x + "Ms" for x in ("Read", "Upload", "Write", "Backup", "Join", "Final")]
EXPORT = ("exportClickToMediaMs exportClickToDoneMs exportRunToMediaMs exportRenderMs "
          "exportEncodeAndSaveMs exportIoTailMs exportFieldsColdMs exportFieldsHitMs "
          "exportFilmLogMs exportFromFilmLogMs exportSpatialEndpointsMs exportPhysicalMs "
          "exportPhysicalAccumulateMs exportMapAcquireMs exportMapFillMs exportSourceIoMs "
          "exportReadbackWaitMs exportReadbackCopyMs exportQueueCapacityMs exportReadWorkerMs "
          "exportUploadWorkerMs exportWriteWorkerMs exportOutputCommitMs gpuBatches gpuFallbacks "
          "gpuBindRequests gpuBindHits gpuBindMisses gpuBindUncacheable gpuBindHitPct").split()
DETAIL = ("detailRequestToCenterMs detailRequestToNinetyMs detailRequestToCompleteMs "
          "detailUpWaitMs detailUpToCenterMs detailUpToNinetyMs detailUpToCompleteMs "
          "detailRequestWaitMs detailViewportCells detailProofGapCells detailTimingFIRST_DRAW "
          "detailNativeWORKER_QUEUE_MS detailNativeMAIN_HANDOFF_MS detailNativeCHAIN_MS "
          "detailNativeGPU_SUBMIT_DELTA detailNativeFILM_LOG_PIXELS detailNativeFILM_LOG_HIT_PIXELS "
          "detailNativeGLOBAL_FIELDS_MS detailNativePROOF_TILE_MS").split()
PREVIEW = ("gpuBatches gpuFallbacks previewPreparationMs previewSourceAcquireMs "
           "previewTimingNEXT_DRAW previewTimingJNI_ENTER previewTimingJNI_EXIT "
           "previewTimingADOPTED previewTimingDEBOUNCE_END previewReleaseToDrawMs "
           "previewSliderFrameIntervalMs preparedPipelinePrepareMs preparedFrontHits "
           "preparedFrontMisses preparedFrontBuildNanoseconds preparedCalibrationHits "
           "preparedCalibrationMisses preparedCalibrationBuildNanoseconds preparedCacheLiveBytes "
           "preparedCacheRetainedBytes preparedCalibrationRetainedBytes").split()
PREVIEW_GROUP = ("previewKind previewOriginKind previewSliderPhase previewTimingHandle gpuStage "
                 "gpuActive gpuFallbacks previewScienceCacheHit previewFilmLogCacheHit "
                 "previewCorrectedDensityCacheHit previewSourcePrefetched previewRefinedCacheMode detailSourceCacheHit").split()
PREWARM = ("prewarmAttempts prewarmSkipped prewarmNativeAttempts prewarmPublished "
           "prewarmUsed prewarmWasted prewarmNativeSkipped prewarmCancelled").split()


def load(path):
    text = Path(path).read_text(encoding="utf-8-sig")
    for candidate in [text, *reversed(text.splitlines())]:
        if not candidate.lstrip().startswith("{"):
            continue
        try:
            obj = json.loads(candidate)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict) and isinstance(obj.get("events"), list):
            return obj
    raise ValueError("No diagnostic snapshot with events")


def select(info, keys):
    return {k: info[k] for k in keys if info.get(k) is not None}


def grid_size(info):
    if "detailGridWidth" in info and "detailGridHeight" in info:
        return dict(width=info["detailGridWidth"], height=info["detailGridHeight"])
    return {}


def numbers(info, keys):
    return {k: v for k, v in select(info, keys).items()
            if type(v) in (float, int) and math.isfinite(v) and v >= 0}


def distribution(values, higher_is_better=False):
    ordered = sorted(values)
    n = len(values)
    result = {"n": n, "median": statistics.median(ordered),
              "worst": ordered[0 if higher_is_better else -1], "enoughForMedian": n >= 5}
    if n >= 20:
        result["p95"] = ordered[math.ceil(n * .95) - 1]
    return result


def assess(kind, group, fields):
    """Targets are specific to the 6144 x 8192 PKJ110 case, not universal limits."""
    if group.get("deviceModel") != "PKJ110":
        return {}
    checks = {}
    original = (group.get("width"), group.get("height")) == (6144, 8192)
    film = group.get("film")
    black_mist = (group.get("diffusionFilter") == "black_pro_mist"
                  and group.get("diffusionStrength") == 0.5)
    if kind == "import" and original and group.get("importDecodedRawFormat") == "DNG":
        checks["durationMs"] = 900
    if kind == "export" and original and group.get("gpuActive") and group.get("gpuFallbacks") == 0:
        checks.update(gpuBindHitPct=90, exportIoTailMs=25, exportWaitBackupMs=0)
        if black_mist and group.get("fieldCache") == "cold" and group.get("filmLog") == "render":
            profile = (film, group.get("filmFormatMm"), group.get("outputRoute"))
            target = {("cinestill_800t", 35, "print"): 3500, ("kodak_trix", 8, "direct"): 2500,
                      ("kodak_portra_400", 35, "print"): 2500}.get(profile)
            if target is not None and group.get("autoExposure") is True:
                checks["exportClickToMediaMs"] = target
    if (kind == "detail" and original and not group.get("recipeInferred") and black_mist
            and group.get("detailEntry") == "DIRECT" and group.get("detailNativeCAMERA_FIELD_HITS") == 0
            and group.get("detailCpuFallback") is False and group.get("detailActualBackend") == "WGPU"
            and (film, group.get("filmFormatMm"), group.get("outputRoute"))
            in (("cinestill_800t", 35, "print"), ("kodak_trix", 8, "direct"))):
        checks["detailRequestToCompleteMs"] = 800
        if film == "cinestill_800t":
            checks["detailRequestToCenterMs"] = 350
    targets = {}
    for name, limit in checks.items():
        stats = fields.get(name)
        direction = ">=" if name == "gpuBindHitPct" else "<="
        status = "missing"
        if stats:
            hit = stats["median"] >= limit if direction == ">=" else stats["median"] <= limit
            status = ("met" if hit else "missed") if stats["enoughForMedian"] else "insufficient_samples"
        targets[name] = dict(limit=limit, direction=direction, status=status)
    return targets


def validate(values):
    if all(k in values for k in WAITS + ["exportIoTailMs"]):
        if abs(sum(values[k] for k in WAITS) - values["exportIoTailMs"]) > .01:
            yield "wait_total"
    if all(k in values for k in COUNTERS[:3] + ["gpuBatches"]):
        if sum(values[k] for k in COUNTERS[:3]) != values["gpuBatches"]:
            yield "submit_total"
    if values.get("gpuBindRequests") and "gpuBindHits" in values:
        hits, total = values["gpuBindHits"], values["gpuBindRequests"]
        if "gpuBindHitPct" in values and abs(hits * 100 / total - values["gpuBindHitPct"]) > .00501:
            yield "bind_percentage"
        if "gpuBindMisses" in values and "gpuBindUncacheable" in values:
            if hits + values["gpuBindMisses"] + values["gpuBindUncacheable"] != total:
                yield "bind_total"
    if "exportQueueCapacityMs" in values and "exportWaitWriteMs" in values:
        if values["exportQueueCapacityMs"] > values["exportWaitWriteMs"] + .01:
            yield "queue_wait"
    if all(k in values for k in ("detailRequestToCompleteMs", "detailTimingFIRST_DRAW", "detailRequestWaitMs")):
        if values["detailRequestToCompleteMs"] != values["detailTimingFIRST_DRAW"] + values["detailRequestWaitMs"]:
            yield "detail_total"
    if all(k in values for k in ("detailUpToCompleteMs", "detailTimingFIRST_DRAW", "detailUpWaitMs")):
        if values["detailUpToCompleteMs"] != values["detailTimingFIRST_DRAW"] + values["detailUpWaitMs"]:
            yield "detail_up_total"


def joined_runs(reports, excluded, warnings):
    """Fold overlapping windows before linking starts, completions and draws."""
    runs = defaultdict(dict)
    sources = defaultdict(dict)
    conflicts = set()
    for report_no, obj in enumerate(reports, 1):
        if obj.get("eventCount", len(obj["events"])) != len(obj["events"]):
            warnings.append([report_no, "event_count"])
        if obj.get("crossRunTimeUncertain"):
            warnings.append([report_no, "cross_run_clock"])
        local = defaultdict(list)
        for event in obj["events"]:
            local[event["runId"]].append(event)
        for run_id, events in local.items():
            if len({e["sequence"] for e in events}) != len(events):
                warnings.append([report_no, "duplicate_sequence"])
                continue
            merged = runs[run_id]
            overlap = False
            for event in events:
                seq = event["sequence"]
                if seq in merged:
                    # The time projected into the new snapshot window can
                    # change. The recorded operation, payload and clock cannot.
                    overlap = True
                    if any(merged[seq].get(key) != event.get(key) for key in (
                            "elapsedMs", "operation", "operationId", "stage", "outcome", "info")):
                        conflicts.add(run_id)
                        warnings.append([report_no, seq, "conflicting_event"])
                    origin = sources[run_id][seq][1]
                    if obj.get("snapshotUtcMs", 0) >= origin.get("snapshotUtcMs", 0):
                        continue
                merged[seq] = event
                sources[run_id][seq] = report_no, obj
            if overlap:
                excluded["duplicate_snapshot"] += 1
    for run_id, merged in runs.items():
        if run_id in conflicts:
            excluded["conflicting_run"] += 1
            continue
        yield [merged[seq] for seq in sorted(merged)], sources[run_id]


def summarise(reports):
    rows, warnings, prewarm = [], [], []
    excluded = Counter()
    for events, sources in joined_runs(reports, excluded, warnings):
        # The Android counters belong to the process. Native counters
        # belong to one engine handle. A later export must not overwrite
        # the latest QUICK snapshot, nor can the counters be added.
        snapshots, preview_kinds = {}, {}
        for event in events:
            info = event["info"]
            seq = event["sequence"]
            operation = event["operation"]
            op_id = event["operationId"]
            if operation == "PREVIEW_RENDER" and "previewKind" in info:
                preview_kinds[op_id] = info["previewKind"]
            scope = preview_kinds.get(op_id, "WHOLE_FRAME") if operation == "PREVIEW_RENDER" else operation
            for owner, fields in (("PROCESS", PREWARM[:2]), (scope, PREWARM[2:])):
                values = numbers(info, fields)
                if values:
                    snapshots[owner] = dict(report=sources[seq][0], sequence=seq,
                                            scope=owner, metrics=values)
            results = select(info, ("prewarmFirstImport", "prewarmLastResult", "prewarmLastMiss"))
            if results:
                snapshots["OUTCOMES"] = dict(report=sources[seq][0], sequence=seq,
                                             scope="OUTCOMES", results=results)
        prewarm.extend(snapshots.values())
        ops, draws, contexts = defaultdict(list), {}, {}
        for event in events:
            info = event["info"]
            ops[event["operation"], event["operationId"]].append(event)
            if "previewTimingNEXT_DRAW" in info and "previewTimingOperation" in info:
                draws[info["previewTimingOperation"]] = info

        def record(event, kind, dims, values):
            report_no, obj = sources[event["sequence"]]
            dims.update(select(obj, ["appVersionCode", "engineBuildRevision", "deviceModel"]))
            # A snapshot can include events from before an app update.
            # Never assign the reporting build to an older event.
            if obj.get("gitSha") or "gitSha" in event["info"]:
                dims["gitSha"] = event["info"].get("gitSha", "unknown")
            dims.update(select(event["info"], ["thermalStatus"]))
            issues = list(validate(values))
            warnings.extend([report_no, event["sequence"], issue] for issue in issues)
            rows.append(dict(report=report_no, sequence=event["sequence"], kind=kind,
                             group=dims, metrics=values, valid=not issues))

        for (op, op_id), span in ops.items():
            start, end = span[0], span[-1]
            if op not in ("EXPORT_ATTEMPT", "PREVIEW_RENDER", "IMPORT"):
                continue
            if start["stage"] != "START" or end["stage"] != "END" or end.get("outcome") != "SUCCESS":
                excluded[op + "_" + str(end.get("outcome", "INCOMPLETE"))] += 1
                continue
            info = {k: v for event in span for k, v in event["info"].items()}
            if op == "IMPORT":
                dims = select(info, ["importDecodedRawFormat", "importSuffix", "width", "height"])
                record(start, "import", dims, numbers(info, [
                    "durationMs", "importRawDecodeMs", "importRawNativeMs", "importRawPreviewMs"]))
            elif op == "PREVIEW_RENDER":
                recipe = select(info, RECIPE + ["width", "height"])
                recipe["previewKind"] = info.get("previewKind", "WHOLE_FRAME")
                native = next((e["info"] for e in span if e["stage"] == "NATIVE_EXIT"), {})
                timing = {**info, **draws.get(op_id, {})}
                recipe.update(select(timing, PREVIEW_GROUP))
                values = numbers(timing, PREVIEW)
                values.update(numbers({"nativeMs": native.get("durationMs"),
                                       "renderMs": end["info"].get("durationMs")}, ["nativeMs", "renderMs"]))
                if recipe["previewKind"] != "WHOLE_FRAME" and "previewTimingNEXT_DRAW" not in values:
                    excluded["preview_without_draw"] += 1
                record(start, "preview", recipe, values)
            else:
                window = [e for e in events if start["sequence"] <= e["sequence"] <= end["sequence"]]
                def matching(name, stage):
                    return [e for e in window if e["operation"] == name and e["stage"] == stage]
                starts = matching("EXPORT_RENDER", "START")
                exits = matching("EXPORT_RENDER", "NATIVE_EXIT")
                encodes = matching("EXPORT_ENCODE", "START")
                commits = matching("EXPORT_ENCODE", "MEDIA_COMMITTED")
                if (len(matching("EXPORT_ATTEMPT", "START")) != 1 or len(commits) != 1
                        or len(encodes) != 1 or commits[0]["operationId"] != encodes[0]["operationId"]):
                    excluded["incomplete_or_overlapping_export"] += 1
                    continue
                if encodes[0]["info"].get("encodedPayloadCacheHit"):
                    excluded["payload_hit"] += 1
                    continue
                if len(starts) != 1 or len(exits) != 1 or starts[0]["operationId"] != exits[0]["operationId"]:
                    excluded["ambiguous_render"] += 1
                    continue
                recipe = select(starts[0]["info"], RECIPE + ["width", "height"])
                gpu = exits[0]["info"]
                recipe["fieldCache"] = ("hit" if "exportFieldsHitMs" in gpu else
                                        "cold" if "exportFieldsColdMs" in gpu else "unknown")
                recipe["filmLog"] = ("replay" if "exportFilmLogCorruptMs" in gpu else
                                     "hit" if "exportFilmLogHitMs" in gpu else
                                     "render" if "exportFilmLogMs" in gpu else "unknown")
                recipe.update(select(gpu, ["gpuActive", "gpuFallbacks"]))
                values = numbers({**info, **gpu}, EXPORT + WAITS + COUNTERS)
                plans = matching("EXPORT_PLAN", "START")
                if len(plans) == 1:
                    t = commits[0]["elapsedMs"] - plans[0]["elapsedMs"]
                    if t >= 0:
                        values["planToMediaMs"] = t
                record(start, "export", recipe, values)

        # Whole-frame draw callbacks have their own IDs, unrelated to
        # PREVIEW_RENDER. Keep them separate even when consecutive.
        previous_frame = {}
        for event in events:
            info = event["info"]
            if event["operation"] == "PREVIEW_RENDER" and event["stage"] == "START":
                previous_frame = select(info, RECIPE)
            # Re-presenting the current bitmap has no corresponding render
            # operation. Never attribute a prior render's recipe or cost.
            if (event["operation"] == "PREVIEW_PRESENTATION" and info.get("previewKind") == "CACHED"
                    and "previewTimingTerminal" in info and "previewTimingOperation" not in info):
                if (info.get("previewTimingTerminal") == "DRAW_CALLBACK"
                        and "previewTimingNEXT_DRAW" in numbers(info, PREVIEW)):
                    group = select(info, RECIPE + ["width", "height"] + PREVIEW_GROUP)
                    record(event, "preview", group, numbers(info, PREVIEW))
                else:
                    excluded["cached_without_draw"] += 1
            if info.get("detailKind") in ("OPEN", "PREWARM") and "detailAttempt" in info:
                contexts[info["detailAttempt"]] = info, previous_frame
            if info.get("detailKind") == "WHOLE_FRAME":
                if info.get("detailTerminal") != "DRAW_CALLBACK" or "detailTimingFIRST_DRAW" not in info:
                    excluded["incomplete_whole_frame"] += 1
                    continue
                recipe = select(info, RECIPE) or dict(previous_frame, recipeInferred=True)
                recipe.update(grid_size(info))
                record(event, "wholeFrameDraw", recipe, numbers(info, [
                    "detailTimingRETURNED", "detailTimingADOPTED", "detailTimingFIRST_DRAW"]))
                continue
            if info.get("detailKind") != "VIEWPORT":
                continue
            pan = info.get("detailPan") is True
            complete = "detailUpToCompleteMs" if pan else "detailRequestToCompleteMs"
            if info.get("detailTerminal") != "DRAW_CALLBACK" or complete not in numbers(info, [complete]):
                excluded["incomplete_viewport"] += 1
                continue
            opened, previous = contexts.get(info.get("detailContext"), ({}, {}))
            recipe = select({**opened, **info}, RECIPE + ["width", "height"])
            if not recipe:
                recipe = dict(previous, recipeInferred=True)
            recipe.update(grid_size({**opened, **info}))
            recipe.update(select(info, ["detailEntry", "detailActualBackend", "detailCpuFallback", "detailPan"]))
            if pan:
                # Reuse the source recipe, never attribute open work to later pans.
                record(event, "detail", recipe, numbers(info, DETAIL))
                continue
            recipe.update(select(opened, ["detailSourceCacheHit", "detailNativeCAMERA_FIELD_HITS"]))
            values = numbers({**opened, **info}, DETAIL)
            # A viewport can report zero for work already done during open.
            # Keep that observation separate from the opening stages.
            for key in ("detailNativeGLOBAL_FIELDS_MS", "detailNativePROOF_TILE_MS"):
                if key in opened:
                    if key in info:
                        if key in values:
                            values["viewport" + key.removeprefix("detail")] = values.pop(key)
                    values.update(numbers(opened, [key]))
            record(event, "detail", recipe, values)
    groups = defaultdict(lambda: defaultdict(list))
    for row in rows:
        if row["valid"]:
            for name, value in row["metrics"].items():
                groups[row["kind"], json.dumps(row["group"], sort_keys=True)][name].append(value)
    stats = [dict(kind=kind, group=json.loads(dims),
                  metrics={k: distribution(v, k == "gpuBindHitPct") for k, v in fields.items()})
             for (kind, dims), fields in groups.items()]
    for summary in stats:
        summary["targets"] = assess(summary["kind"], summary["group"], summary["metrics"])
    return dict(rows=rows, statistics=stats, prewarm=prewarm, excluded=dict(excluded), warnings=warnings)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="+", type=Path)
    args = parser.parse_args()
    print(json.dumps(summarise(load(p) for p in args.files), ensure_ascii=False, indent=2, allow_nan=False))
