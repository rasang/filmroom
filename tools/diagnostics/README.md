# 复核暗房诊断

使用 Python 3.10 或更新版本，在仓库根目录运行下列命令。脚本只读取本地文件，不联网。支持应用导出的 TXT 和单份 JSON。

```sh
python3 tools/diagnostics/filmroom_report.py reports/*.txt > summary.json
python3 -m unittest discover -s tools/diagnostics
```

每次对比只放入同一设备、同一张源图和同一组编辑的记录。脚本没有照片标识，无法区分内容不同但尺寸相同的源图。新旧包交替运行，固定视口、缩放、导出顺序和系统电源模式。分开采集首次打开、热缓存、预热后直开和连续调参。原图和整图的老记录缺少配方时，脚本会标记从邻近事件推断的字段。请勿把它们用于精确配方验收。

## 如何读结果

- `rows` 逐次列出事件序号、分组和观测值。重复导出的重叠快照按单次进程内事件去重。新版本按事件记录的构建号和温控级别分组。跨版本缺少构建号的事件记作 `unknown`。
- `statistics` 汇总校验通过的记录。每个指标单独给出样本数、中位数和最差值。命中率取最低值，时间取最高值。样本少于 5 次时只作观察，满 20 次才给出 P95。延迟 P95 使用向上取整的秩。
- `targets` 仅针对 PKJ110 上的 6144 × 8192 场景。空对象表示不适用。样本不足、字段缺失和未达目标分别为 `insufficient_samples`、`missing` 和 `missed`。
- `excluded` 统计未完成、重复、命中已编码成品或无法明确归属的观测。`warnings` 列出计数、时序或记录结构异常。各指标的样本数可能不同，缺失值不会按零处理。

## 时间与计数

导出以 `exportClickToMediaMs` 衡量用户等待。准备、GPU 计算、映射、读写和编码可能重叠。`exportIoTailMs` 只统计六项直接等待之和。映射、回读和队列细分能定位阻塞，不能再次加进总时长。三段 GPU 提交数相加应等于 `gpuBatches`。预热计数是进程快照，不能逐帧求和。

普通预览的请求至绘制取 `previewTimingNEXT_DRAW`。2K 和 3K 的绘制另见 `wholeFrameDraw` 中的 `detailTimingFIRST_DRAW`，与渲染请求使用各自的事件编号。原图视口只统计完整绘制回调，中心、90% 和整屏用时共用起点。只到 90% 后撤销的视口不会被记作完成。后续平移按 `detailPan=true` 单列，使用本次松手到绘制的时间，不重复计算打开阶段。

多份快照会先按进程和事件序号合并，再连接请求和绘制。相同序号的操作、时钟或参数冲突时，整次进程记录会从统计中排除。窗口时间随导出时刻变化，不参与冲突判断。`report` 指向操作起点所在的原始文件序号，按命令行从 1 开始计数。

滑杆按 `previewSliderPhase` 分组。`previewSliderFrameIntervalMs` 是同一手势相邻绘制回调的间隔，`previewReleaseToDrawMs` 是松手到绘制的时间。首帧没有间隔时保持缺失。`prewarm` 按进程及操作类型分别保留最近一次有效快照。`PROCESS` 为应用计数，`QUICK` 等为相应引擎的计数，`OUTCOMES` 保留首次导入结果、最近结果和上次未命中原因。切换引擎后计数可能重置，各快照不可累加。视口与打开记录都包含全局场或首块用时时，打开值保留在 `detailNative` 项，视口自己的值单列为 `viewportNative` 项。

已有图像的再次绘制归入 `CACHED`，不借用上一张的配方或渲染时长。科学计算缓存、线性缓存、GPU 阶段和冷暖句柄按日志中可用的字段分组。2K 和 3K 整图的首次绘制从静置延时和上一段详情退出之后开始计时。原图 `detailUpToCompleteMs` 才能衡量从松手到整屏绘制的耗时。

### Recovery, zoom admission and native stage times

- `recovery` reports restore settings and outcomes, original and working-file states, grant results with import origin and cleanup counts. It excludes paths, hashes and URIs. A cleanup count alone cannot establish why a session was unavailable.
- `wholeFrames` retains attempted edges, failures, retirements and fresh admission samples. Use this list for success and fallback rates. Only observed draws contribute to `wholeFrameDraw` latency.
- `writePasses` on an export row decodes the optional `gpuWritePassesUs` vector. Each slash-separated row records phase, mapped flag, plan/writer/extra/peak bytes, stalls and four microsecond durations for queue wait, upload wait, writer work and drain. The report converts durations to milliseconds. A single oversized core is drained synchronously. Queue wait is included in write wait. Worker times and history overlap are diagnostics, not additional critical-path time.
- Import fields ending in `Us` are microseconds. The SDK stages cover read, linearization, development and rendering. Development includes demosaicing when needed. `importDngWorkers` is the admitted worker limit. `importDngGainUs` measures a Stage 2 operation list containing consecutive gain maps, including other operations in that list. This interval is part of `importDngLinearizeUs` and can be reported even if the maps could not be fused. Direct output happens inside rendering, and `importDngSlabWriteUs` is summed across workers. Only a separate fallback writer reports `importDngOutputUs`.
- `negativePreviews` reports generation results and actual draws independently. It links an event only to a unique earlier export start in the same process with the same explicit attempt number.
