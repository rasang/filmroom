// Filmroom's full-size, unmasked SDR profile path. Use SDK colour transforms,
// profile tables, pedestal, exposure tone and output gamma, including the
// deferred headroom correction. The zero-black/white-one exposure ramp is
// exactly a pin to [0,1], with negative zero becoming positive zero. Operate
// on a short RGB row in L1 and put the result directly in the output tile.
class FilmLinearRenderTask final : public dng_filter_task {
	struct ColorMap {
		AutoPtr<dng_hue_sat_map> map;
		AutoPtr<dng_1d_table> encode, decode;
		void Set(dng_memory_allocator &allocator, dng_hue_sat_map *value, uint32 encoding) {
			map.Reset(value);
			if (map.Get() && encoding != encoding_Linear) {
				BuildHueSatMapEncodingTable(allocator, encoding, encode, decode, false);
			}
		}
		void Apply(real32 *r, real32 *g, real32 *b, uint32 n) const {
			if (map.Get()) DoBaselineHueSatMap(r, g, b, r, g, b, n,
				*map.Get(), encode.Get(), decode.Get(), false);
		}
	};

	dng_point fOffset;
	dng_vector fWhite;
	dng_matrix fToRGB, fToOutput;
	ColorMap fCameraMap, fLook;
	std::shared_ptr<const dng_gain_table_map> fGainMap;
	real32 fExposureWeight;
	AutoPtr<dng_1d_table> fBlack, fGamma;
	dng_1d_table fTone;

	FilmLinearRenderTask(dng_host &host, dng_negative &neg, dng_image &dst, dng_render &params,
						 const dng_camera_profile &profile, real64 baseline)
		: dng_filter_task("FilmLinearRender", *neg.Stage3Image(), dst),
		  fOffset(neg.DefaultCropArea().TL()),
		  fExposureWeight((real32) std::pow(2.0, baseline)) {
		fSrcPixelType = fDstPixelType = ttFloat;
		auto &allocator = host.Allocator();
		if (neg.Stage3BlackLevel()) {
			fBlack.Reset(new dng_1d_table());
			fBlack->Initialize(allocator, dng_function_zero_offset(neg.Stage3BlackLevelNormalized()));
		}
		AutoPtr<dng_color_spec> spec(neg.MakeColorSpec(params.CameraProfileID()));
		if (params.WhiteXY().IsValid()) spec->SetWhiteXY(params.WhiteXY());
		else if (neg.HasCameraNeutral()) spec->SetWhiteXY(spec->NeutralToXY(neg.CameraNeutral()));
		else if (neg.HasCameraWhiteXY()) spec->SetWhiteXY(neg.CameraWhiteXY());
		else spec->SetWhiteXY(D55_xy_coord());
		fWhite = spec->CameraWhite();
		const auto &working = dng_space_ProPhoto::Get();
		fToRGB = working.MatrixFromPCS() * spec->CameraToPCS();
		if (fWhite.Count() < 3 || fToRGB.Rows() != 3 || fToRGB.Cols() < 3) ThrowBadFormat();
		fCameraMap.Set(allocator, profile.HueSatMapForWhite(spec->WhiteXY()), profile.HueSatMapEncoding());
		if (profile.HasLookTable()) {
			fLook.Set(allocator, new dng_hue_sat_map(profile.LookTable()), profile.LookTableEncoding());
		}
		if (profile.HasProfileGainTableMap()) fGainMap = profile.ShareProfileGainTableMap();
		else if (neg.HasProfileGainTableMap()) fGainMap = neg.ShareProfileGainTableMap();
		const dng_function_exposure_tone tone(params.Exposure() + baseline);
		fTone.Initialize(allocator, dng_1d_concatenate(tone, params.ToneCurve()));
		const auto &output = params.FinalSpace(&profile);
		fToOutput = output.MatrixFromPCS() * working.MatrixToPCS();
		if (!output.GammaFunction().IsIdentity()) {
			fGamma.Reset(new dng_1d_table());
			fGamma->Initialize(allocator, output.GammaFunction());
		}
	}

	dng_rect SrcArea(const dng_rect &dst) override { return dst + fOffset; }

	void ProcessArea(uint32, dng_pixel_buffer &src, dng_pixel_buffer &dst) override {
		const uint32 n = src.fArea.W();
		// Direct strips never exceed 2048 columns. Keep scratch off the
		// stack of nested decoder calls and fully isolate it per worker.
		thread_local real32 row[3][2048];
		if (n > 2048 || dst.fArea.W() != n || src.fArea.H() != dst.fArea.H()) ThrowBadFormat();
		for (int32 y = src.fArea.t; y < src.fArea.b; ++y) {
			real32 *rgb[3], *out[3];
			for (int p = 0; p < 3; ++p) {
				rgb[p] = src.DirtyPixel_real32(y, src.fArea.l, p);
				out[p] = dst.DirtyPixel_real32(y - fOffset.v, dst.fArea.l, p);
				if (fBlack.Get()) DoBaseline1DTable(rgb[p], rgb[p], n, *fBlack.Get());
			}
			auto *r = row[0], *g = row[1], *b = row[2];
			DoBaselineABCtoRGB(rgb[0], rgb[1], rgb[2], r, g, b, n, fWhite, fToRGB);
			fCameraMap.Apply(r, g, b, n);
			if (fGainMap) DoBaselineProfileGainTableMap(r, g, b, r, g, b, n, y, src.fArea.l,
														fSrcImage.Bounds(), fExposureWeight, *fGainMap, false);
			for (auto &channel : row) {
				uint32 i = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
				// Preserve ramp's <= comparison (-0 becomes +0) and
				// SDK Min_real32's unordered result (NaN becomes 1).
				const auto zero = vdupq_n_f32(0), one = vdupq_n_f32(1);
				for (; i + 4 <= n; i += 4) {
					const auto x = vld1q_f32(channel + i);
					vst1q_f32(channel + i, vbslq_f32(vcleq_f32(x, zero), zero, NeonMinExact(x, one)));
				}
#endif
				for (; i < n; ++i) {
					const real32 x = channel[i];
					channel[i] = x <= 0.0f ? 0.0f : Min_real32(x, 1.0f);
				}
			}
			fLook.Apply(r, g, b, n);
			DoBaselineRGBTone(r, g, b, r, g, b, n, fTone);
			DoBaselineRGBtoRGB(r, g, b, out[0], out[1], out[2], n, fToOutput, false);
			if (fGamma.Get()) for (auto *channel : out) DoBaseline1DTable(channel, channel, n, *fGamma.Get());
		}
	}

public:
	static dng_image *Render(dng_host &host, dng_negative &neg, dng_render &params) {
		const auto area = neg.DefaultCropArea();
		const auto *src = neg.Stage3Image();
		if (!src || src->Planes() != 3 || neg.IsMonochrome() || neg.TransparencyMask() ||
			area.IsEmpty() || area.W() != neg.DefaultFinalWidth() || area.H() != neg.DefaultFinalHeight() ||
			params.MaximumSize() || params.Shadows() != 0.0 || params.FinalPixelType() != ttFloat ||
			params.FinalSpace(nullptr).IsMonochrome() || !params.ToneCurve().IsIdentity() ||
			!std::isfinite(neg.ShadowScale())) return params.Render();
		const auto &id = params.CameraProfileID();
		const real64 baseline = neg.TotalBaselineExposure(id) - std::log(neg.Stage3Gain()) / std::log(2.0);
		if (!std::isfinite(baseline) || !(params.Exposure() + baseline <= 0.0)) return params.Render();
		dng_camera_profile profile;
		if (!neg.GetProfileByID(id, profile) || profile.IsHDR() ||
			profile.HasMaskedRGBTables() || profile.ToneCurve().IsValid()) return params.Render();
		AutoPtr<dng_image> image(host.Make_dng_image(area.Size(), 3, ttFloat));
		FilmLinearRenderTask task(host, neg, *image.Get(), params, profile, baseline);
		host.PerformAreaTask(task, image->Bounds());
		return image.Release();
	}
};
