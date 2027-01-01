// Four independent CFA phases do not need four round trips through a
// uint16 image. Retain the SDK gain interpolator and its precise horizontal
// restart boundaries, since changing a tile's origin can change rounding.
class BayerGainTask final : public dng_area_task {
	struct Map {
		dng_opcode_GainMap *op;
		dng_rect bounds;
		int32 step;
	};
	Map fMaps[4];
	uint32 fCount = 0;
	dng_negative &fNegative;
	dng_image &fImage;
	AutoPtr<dng_memory_block> fBuffers[kMaxMPThreads];
public:
	BayerGainTask(dng_negative &negative, dng_image &image)
		: dng_area_task("FilmBayerGains"), fNegative(negative), fImage(image) {}

	// Surrounding opcodes may change the image or its bounds, so qualify
	// each run only after applying its predecessors. Lists using the SDK's
	// stateful WarpRectilinear2 skip rule stay entirely with the SDK.
	static bool ApplyList(dng_host &host, dng_opcode_list &list, dng_negative &negative,
						  AutoPtr<dng_image> &image) {
		bool consecutive = false;
		for (uint32 i = 0; i < list.Count(); ++i) {
			const auto &op = list.Entry(i);
			if (op.Stage() != 2 || op.OpcodeID() == dngOpcode_WarpRectilinear2) return false;
			if (i && op.OpcodeID() == dngOpcode_GainMap &&
				list.Entry(i - 1).OpcodeID() == dngOpcode_GainMap) consecutive = true;
		}
		if (!consecutive) return false;
		for (uint32 start = 0; start < list.Count();) {
			uint32 end = start;
			while (end < list.Count() && list.Entry(end).OpcodeID() == dngOpcode_GainMap) ++end;
			if (end - start >= 2 && end - start <= 4) {
				BayerGainTask gains(negative, *image);
				if (gains.CanCombine(list, start, end)) {
					gains.Apply(host);
					start = end;
					continue;
				}
			}
			// Keep every intermediate quantization for overlapping or
			// non-CFA maps, and preserve the order of other opcodes.
			do {
				auto &op = list.Entry(start++);
				if (op.AboutToApply(host, negative, image->Bounds(), image->Planes())) {
					op.Apply(host, negative, image);
					if (!image.Get()) ThrowBadFormat();
				}
			} while (start < end);
		}
		return true;
	}

private:
	bool CanCombine(dng_opcode_list &list, uint32 start, uint32 end) {
		const auto bounds = fImage.Bounds();
		if (fImage.Planes() != 1 ||
			fImage.PixelType() != ttShort || bounds.IsEmpty() ||
			bounds.W() > 16384 || bounds.l != 0 || bounds.t != 0) return false;
		unsigned phases = 0;
		for (uint32 i = start; i < end; ++i) {
			auto *op = dynamic_cast<dng_opcode_GainMap *>(&list.Entry(i));
			if (!op || op->Stage() != 2) return false;
			const auto &spec = op->AreaSpec();
			if (spec.Area().IsEmpty() || spec.Plane() != 0 || spec.Planes() != 1 ||
				spec.RowPitch() != 2 || spec.ColPitch() != 2) return false;
			const auto area = op->ModifiedBounds(bounds);
			if (area.IsEmpty()) return false;
			const unsigned phase = 1u << (2 * (area.t & 1) + (area.l & 1));
			// Overlapping maps require the intermediate uint16 rounding.
			if (phases & phase) return false;
			phases |= phase;
			fMaps[fCount++] = {op, area, FindTileSize(area).h};
		}
		fMaxTileSize = dng_point(8, (int32) bounds.W());
		return true;
	}

	void Apply(dng_host &host) {
		for (uint32 i = 0; i < fCount; ++i) {
			auto &entry = fMaps[i];
			if (!entry.op->AboutToApply(host, fNegative, fImage.Bounds(), 1)) {
				entry.op = nullptr;
			}
		}
		host.PerformAreaTask(*this, fImage.Bounds());
	}

	void Start(uint32 threads, const dng_rect &, const dng_point &tileSize,
			   dng_memory_allocator *allocator, dng_abort_sniffer *) override {
		const auto bytes = ComputeBufferSize(ttFloat, tileSize, 1, padSIMDBytes);
		for (uint32 i = 0; i < threads; ++i) fBuffers[i].Reset(allocator->Allocate(bytes));
		for (uint32 i = 0; i < fCount; ++i) {
			if (auto *op = fMaps[i].op) {
				op->Prepare(fNegative, threads, tileSize, fImage.Bounds(), 1, ttFloat, *allocator);
			}
		}
	}

	void Process(uint32 tid, const dng_rect &tile, dng_abort_sniffer *sniffer) override {
		dng_pixel_buffer buffer(tile, 0, 1, ttFloat, pcRowInterleavedAlignSIMD,
								fBuffers[tid]->Buffer());
		fImage.Get(buffer);
		for (uint32 i = 0; i < fCount; ++i) {
			const auto &map = fMaps[i];
			if (!map.op) continue;
			dng_abort_sniffer::SniffForAbort(sniffer);
			for (int32 x = map.bounds.l; x < map.bounds.r; x += map.step) {
				const dng_rect area = tile & dng_rect(map.bounds.t, x, map.bounds.b,
													  std::min(map.bounds.r, x + map.step));
				if (area.NotEmpty()) {
					map.op->ProcessArea(fNegative, tid, buffer, area, fImage.Bounds());
				}
			}
		}
		fImage.Put(buffer);
	}
};
