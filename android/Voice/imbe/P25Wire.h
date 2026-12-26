#pragma once
#include "imbe_vocoder_impl.h"

// Conduit P25 full-rate speech. Each 88-bit packet has two byte-aligned
// groups. Accumulate the fields as integers, independent of host endianness.
namespace p25wire {
inline void store(uint8_t* dest, unsigned bytes, uint64_t value) {
    while (bytes) {
        dest[--bytes] = static_cast<uint8_t>(value);
        value >>= 8;
    }
}
inline uint64_t load(const uint8_t* src, unsigned bytes) {
    uint64_t value = 0;
    while (bytes--) value = (value << 8) | *src++;
    return value;
}
inline void pack(const int16_t* fields, uint8_t* wire) {
    uint64_t a = 0, b = 0;
    for (int j = 0; j < 4; ++j) a = (a << 12) | (fields[j] & 4095);
    for (int j = 4; j < 7; ++j) b = (b << 11) | (fields[j] & 2047);
    store(wire, 6, a);
    store(wire + 6, 5, (b << 7) | (fields[7] & 127));
}
inline void unpack(const uint8_t* wire, int16_t* fields) {
    const auto a = load(wire, 6), b = load(wire + 6, 5);
    for (int j = 0; j < 4; ++j) fields[j] = (a >> (36 - 12*j)) & 4095;
    for (int j = 0; j < 3; ++j) fields[j+4] = (b >> (29 - 11*j)) & 2047;
    fields[7] = b & 127;
}
inline void compress(imbe_vocoder_impl& codec, int16_t* pcm, uint8_t* wire) {
    int16_t fields[8]{};
    codec.imbe_encode(fields, pcm);
    pack(fields, wire);
}
inline void expand(imbe_vocoder_impl& codec, int16_t* pcm, const uint8_t* wire) {
    int16_t fields[8];
    unpack(wire, fields);
    codec.imbe_decode(fields, pcm);
}
}
