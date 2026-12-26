#pragma once
// Conduit fixed-point arithmetic, 2026-12-25. The codec consumes only
// numerical results. There are no global carry or saturation flags.
#include <cstdint>
#include <limits>
#include <type_traits>

using Word16 = int16_t;
using UWord16 = uint16_t;
using Word32 = int32_t;
using UWord32 = uint32_t;
inline constexpr Word16 MAX_16 = INT16_MAX;
inline constexpr Word32 MAX_32 = INT32_MAX;

namespace p25fixed {
template<class T> constexpr T clip(int64_t n) {
    constexpr T low = std::numeric_limits<T>::min(), high = std::numeric_limits<T>::max();
    return n < low ? low : n > high ? high : static_cast<T>(n);
}

// Widen counts before reversal so that -32768 is a valid argument.
// Right shifts round toward minus infinity, including on a C++17 host.
template<class T> constexpr T scale(T n, int power) {
    constexpr int digits = std::numeric_limits<T>::digits;
    if (n == 0) return 0;
    if (power <= -digits) return n < 0 ? -1 : 0;
    if (power >= digits) return n < 0 ? std::numeric_limits<T>::min() : std::numeric_limits<T>::max();
    if (power >= 0) return clip<T>(int64_t(n) * (int64_t{1} << power));
    const int64_t unit = int64_t{1} << -power;
    return static_cast<T>((n < 0 ? int64_t(n) + 1 - unit : n) / unit);
}
template<class T> constexpr T nearest(T n, int places) {
    if (places <= 0) return scale(n, -places);
    if (places > std::numeric_limits<T>::digits) return 0;
    using U = typename std::make_unsigned<T>::type;
    return static_cast<T>(scale(n,-places) + ((U(n) >> (places-1)) & 1));
}
template<class T> inline Word16 headroom(T n) {
    if (!n) return 0;
    const unsigned magnitude = n < 0 ? unsigned(~n) : unsigned(n);
    constexpr int bits = std::numeric_limits<T>::digits;
    return magnitude ? bits - (std::numeric_limits<unsigned>::digits - __builtin_clz(magnitude)) : bits;
}
}
constexpr Word16 add(Word16 x, Word16 y) { return p25fixed::clip<Word16>(int(x)+y); }
constexpr Word16 sub(Word16 x, Word16 y) { return p25fixed::clip<Word16>(int(x)-y); }
constexpr Word16 negate(Word16 x) { return sub(0,x); }
constexpr Word32 L_add(Word32 x, Word32 y) { return p25fixed::clip<Word32>(int64_t(x)+y); }
constexpr Word32 L_sub(Word32 x, Word32 y) { return p25fixed::clip<Word32>(int64_t(x)-y); }
constexpr Word32 L_abs(Word32 x) { return x < 0 ? L_sub(0,x) : x; }

constexpr Word16 shl(Word16 x, Word16 k) { return p25fixed::scale(x,int(k)); }
constexpr Word16 shr(Word16 x, Word16 k) { return p25fixed::scale(x,-int(k)); }
constexpr Word32 L_shl(Word32 x, Word16 k) { return p25fixed::scale(x,int(k)); }
constexpr Word32 L_shr(Word32 x, Word16 k) { return p25fixed::scale(x,-int(k)); }
constexpr Word16 shr_r(Word16 x, Word16 k) { return p25fixed::nearest(x,k); }
constexpr Word32 L_shr_r(Word32 x, Word16 k) { return p25fixed::nearest(x,k); }
inline Word16 norm_l(Word32 x) { return p25fixed::headroom(x); }
inline Word16 norm_s(Word16 x) { return p25fixed::headroom(x); }

constexpr Word16 extract_h(Word32 x) { return static_cast<Word16>(L_shr(x,16)); }
constexpr Word16 extract_l(Word32 x) { return static_cast<Word16>(int(x & 32767) - int(x & 32768)); }
constexpr Word32 L_deposit_l(Word16 x) { return x; }
constexpr Word32 L_deposit_h(Word16 x) { return int32_t(x)*65536; }
constexpr Word16 round(Word32 x) { return extract_h(L_add(x,32768)); }

// Q15 products double to Q31 and saturate before an accumulator is applied.
constexpr Word32 L_mult(Word16 a, Word16 b) { return p25fixed::clip<Word32>(int64_t(a)*b*2); }
constexpr Word16 mult(Word16 a, Word16 b) { return extract_h(L_mult(a,b)); }
constexpr Word16 mult_r(Word16 a, Word16 b) { return round(L_mult(a,b)); }
constexpr Word32 L_mac(Word32 sum, Word16 a, Word16 b) { return L_add(sum,L_mult(a,b)); }
constexpr Word32 L_msu(Word32 sum, Word16 a, Word16 b) { return L_sub(sum,L_mult(a,b)); }
constexpr Word16 div_s(Word16 a, Word16 b) {
    if (a < 0 || b <= 0 || a > b) return 0;
    return p25fixed::clip<Word16>((int32_t(a)*32768)/b);
}
