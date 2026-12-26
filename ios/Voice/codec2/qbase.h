// Conduit 2026-12-25. Codec2 scalar mode parameters and search. LGPL-2.1-only.
#pragma once
#include "defines.h"

constexpr int WO_BITS = 7, E_BITS = 5;
constexpr double E_MIN_DB = -10.0, E_MAX_DB = 40.0;
constexpr double LPCPF_BETA = 0.2, LPCPF_GAMMA = 0.5;
constexpr int LSP_SCALAR_INDEXES = LPC_ORD, LSPD_SCALAR_INDEXES = LPC_ORD;
int nearest_scalar(const lsp_codebook& book, float hz);
