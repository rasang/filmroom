// Private bridge code. The SDK's integer path separately rounds the scaled
// raw sample and the 2x2 black pattern before subtracting at 8 fractional
// bits. Folding the subtraction into one floating-point round would change
// the developed image. Precompute that exact integer sequence per phase.
class BayerLinearizeTask final : public dng_area_task {
public:
	BayerLinearizeTask(dng_host &host, const dng_linearization_info &info,
					   const dng_image &src, dng_image &dst, uint16 pedestal,
					   real64 scale)
		: dng_area_task("FilmBayerLinearize"), fSrc(src), fDst(dst),
		  fArea(info.fActiveArea) {
		fMaxTileSize = dng_point(128, 1024);
		const uint32 range = 65535u - pedestal;
		// Repeated phases are common on phone sensors. Share their exact
		// fixed-point result so all equivalent samples also share cache lines.
		int32 black[4];
		uint32 tables = 0;
		for (uint32 phase = 0; phase < 4; ++phase) {
			const uint32 row = (phase / 2) % info.fBlackLevelRepeatRows;
			const auto correction = Round_int32((info.fBlackLevel[row][phase % 2][0] * scale) *
				(range * 256u));
			uint32 index = 0;
			while (index < tables && black[index] != correction) ++index;
			if (index == tables) black[tables++] = correction;
			fOffset[phase] = index * 65536;
		}
		fTable.Reset(host.Allocate(tables * 65536 * sizeof(uint16)));
		const auto *lut = info.fLinearizationTable.Get();
		const uint32 n = lut ? lut->LogicalSize() / sizeof(uint16) : 0;
		auto *table = fTable->Buffer_uint16();
		for (uint32 i = 0; i < 65536; ++i) {
			const uint32 raw = n ? lut->Buffer_uint16()[std::min(i, n - 1)] : i;
			const int32 level = Round_int32(((raw * scale) * range + pedestal) * 256.0);
			for (uint32 phase = 0; phase < tables; ++phase) {
				const int64 fixed = (int64) level + 128 - black[phase];
				table[phase * 65536 + i] = Pin_uint16((int32) (fixed >> 8));
			}
		}
	}

	dng_rect RepeatingTile1() const override { return fSrc.RepeatingTile(); }
	dng_rect RepeatingTile2() const override { return fDst.RepeatingTile() + fArea.TL(); }

	void Process(uint32, const dng_rect &tile, dng_abort_sniffer *sniffer) override {
		const auto rect = tile - fArea.TL();
		dng_const_tile_buffer src(fSrc, tile);
		dng_dirty_tile_buffer dst(fDst, rect);
		for (int32 y = 0; y < (int32) tile.H(); ++y) {
			if ((y & 31) == 0) dng_abort_sniffer::SniffForAbort(sniffer);
			const uint16 *in = src.ConstPixel_uint16(tile.t + y, tile.l, 0);
			uint16 *out = dst.DirtyPixel_uint16(rect.t + y, rect.l, 0);
			const uint32 phase = ((rect.t + y) & 1) * 2 + (rect.l & 1);
			const auto *even = fTable->Buffer_uint16() + fOffset[phase];
			const auto *odd = fTable->Buffer_uint16() + fOffset[phase ^ 1];
			const int32 width = (int32) tile.W();
			int32 x = 0;
			if (src.fColStep == 1 && dst.fColStep == 1) {
				for (; x + 2 <= width; x += 2) {
					out[x] = even[in[x]];
					out[x + 1] = odd[in[x + 1]];
				}
			}
			for (; x < width; ++x) {
				out[x * dst.fColStep] = ((x & 1) ? odd : even)[in[x * src.fColStep]];
			}
		}
	}
private:
	const dng_image &fSrc;
	dng_image &fDst;
	dng_rect fArea;
	uint32 fOffset[4];
	AutoPtr<dng_memory_block> fTable;
};

class FilmLinearizationInfo final : public dng_linearization_info {
public:
	void Linearize(dng_host &host, dng_negative &negative,
				   const dng_image &src, dng_image &dst) override {
		// Spatial deltas, non-Bayer layouts, small images, floating point
		// destinations and trimmed/invalid areas use the SDK implementation.
		if (src.PixelType() != ttShort || dst.PixelType() != ttShort ||
			src.Planes() != 1 || dst.Planes() != 1 ||
			(fBlackLevelRepeatRows != 1 && fBlackLevelRepeatRows != 2) || fBlackLevelRepeatCols != 2 ||
			fBlackDeltaH.Get() || fBlackDeltaV.Get() ||
			fActiveArea.IsEmpty() || (fActiveArea & src.Bounds()) != fActiveArea ||
			dst.Bounds() != dng_rect(fActiveArea.Size()) ||
			(uint64_t) fActiveArea.W() * fActiveArea.H() < 1024 * 1024) {
			dng_linearization_info::Linearize(host, negative, src, dst);
			return;
		}
		const real64 range = fWhiteLevel[0] - MaxBlackLevel(0);
		if (!(range > 0.0) || !std::isfinite(range)) ThrowBadFormat();
		if (negative.SupportsPreservedBlackLevels(host) && negative.IsSceneReferred()) {
			negative.SetStage3BlackLevel(Stage3BlackLevel(negative, 1));
		}
		BayerLinearizeTask task(host, *this, src, dst, negative.Stage3BlackLevel(), 1.0 / range);
		host.PerformAreaTask(task, fActiveArea);
	}
};
