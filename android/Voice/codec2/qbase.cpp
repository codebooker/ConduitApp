// Conduit 2026-12-25. Scalar search for the two M17 rates. LGPL-2.1-only.
#include "qbase.h"
#include <algorithm>
#include <cassert>
#include <cmath>

int nearest_scalar(const lsp_codebook& book, float hz) {
    assert(book.k == 1 && book.m > 0);
    // Equal distances select the first frequency in transmitted index order.
    const auto nearer = [hz](float left, float right) {
        return std::abs(hz - left) < std::abs(hz - right);
    };
    return static_cast<int>(std::min_element(book.cb, book.cb + book.m, nearer) - book.cb);
}
