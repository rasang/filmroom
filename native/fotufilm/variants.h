// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "FotufilmAotVariants.h"

// The still editor accepts linear frames. Both variants carry the complete
// spatial stage set and support runtime print and reversal gates.
#undef FOTUFILM_AOT_VARIANTS
#define FOTUFILM_AOT_VARIANTS(X) \
    X(color_float, FOTUFILM_AOT_FULL_STAGES | FOTUFILM_FRAME_FLOAT_IO) \
    X(monochrome_float, FOTUFILM_AOT_FULL_STAGES | FOTUFILM_FRAME_FLOAT_IO | FOTUFILM_FRAME_MONOCHROME)
