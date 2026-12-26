// Mobile DMR group voice transmitter. Air interface per ETSI TS 102 361-1
// V2.6.1, sections 5, 7, 9 and annex B. No external codec dependencies.
#include <array>
#include <bit>
#include <cstdint>
#include <cstring>

namespace {
using std::uint8_t;
using std::uint32_t;
using std::uint64_t;
using Control = std::array<uint8_t, 9>;
using Payload = std::array<uint8_t, 33>;
constexpr unsigned color = 1;

void bigEndian(uint8_t* out, uint32_t n, unsigned width) {
    while (width) {
        out[--width] = static_cast<uint8_t>(n);
        n >>= 8;
    }
}

unsigned bit(const uint8_t* data, unsigned index) {
    return (data[index / 8] >> (7 - index % 8)) & 1u;
}

// The payload starts clear. Disjoint fields are written MSB first.
void field(Payload& out, unsigned offset, unsigned count, uint64_t word) {
    for (unsigned i = 0; i < count; ++i) {
        const unsigned j = offset + i;
        const unsigned b = (word >> (count - 1 - i)) & 1u;
        out[j / 8] |= static_cast<uint8_t>(b << (7 - j % 8));
    }
}

// Systematic polynomial division, with optional overall even parity.
// The polynomial includes the leading coefficient.
constexpr unsigned encode(unsigned data, unsigned polynomial, bool extend) {
    const unsigned degree = std::bit_width(polynomial) - 1;
    const unsigned shifted = data << degree;
    unsigned check = shifted;
    while (check >= (1u << degree))
        check ^= polynomial << (std::bit_width(check) - degree - 1);
    const unsigned word = shifted | check;
    return extend ? (word << 1) | (std::popcount(word) & 1u) : word;
}
static_assert(encode(1, 0xc75, true) == 0x18eb);
static_assert(encode(1, 0x139, true) == 0x273);
static_assert(encode(1, 0x13, true) == 0x27);

// RS(12,9) over GF(256). The feedback polynomial is given in B.3.6.
constexpr uint8_t multiply(unsigned x, unsigned y) {
    unsigned result = 0;
    while (y) {
        if (y & 1) result ^= x;
        x = (x << 1) ^ ((x & 0x80) ? 0x11d : 0);
        y >>= 1;
    }
    return static_cast<uint8_t>(result);
}

void fullControl(Payload& out, const Control& lc, bool end) {
    uint8_t data[12]{};
    std::memcpy(data, lc.data(), lc.size());
    for (uint8_t symbol : lc) {
        const unsigned feedback = symbol ^ data[9];
        data[9] = data[10] ^ multiply(feedback, 0x0e);
        data[10] = data[11] ^ multiply(feedback, 0x38);
        data[11] = multiply(feedback, 0x40);
    }
    for (unsigned i = 9; i < 12; ++i) data[i] ^= end ? 0x99 : 0x96;

    // BPTC(196,96). Three reserved bits precede the 96 information
    // bits inside the 13 by 15 matrix. Bit zero lies outside the matrix.
    unsigned rows[13]{};
    for (unsigned i = 0; i < 96; ++i)
        rows[(i + 3) / 11] |= bit(data, i) << (10 - (i + 3) % 11);
    for (unsigned row = 0; row < 9; ++row)
        rows[row] = encode(rows[row], 0x13, false);
    for (unsigned col = 0; col < 15; ++col) {
        unsigned column = 0;
        for (unsigned row = 0; row < 9; ++row)
            column = (column << 1) | ((rows[row] >> col) & 1u);
        const unsigned code = encode(column, 0x13, false);
        for (unsigned i = 0; i < 4; ++i)
            rows[9 + i] |= ((code >> (3 - i)) & 1u) << col;
    }
    for (unsigned i = 0; i < 195; ++i) {
        const unsigned pos = ((i + 1) * 181) % 196;
        field(out, pos < 98 ? pos : pos + 68, 1, rows[i / 15] >> (14 - i % 15));
    }
    const unsigned slotType = encode((color << 4) | (end ? 2u : 1u), 0xc75, true);
    field(out, 98, 10, slotType >> 10);
    field(out, 108, 48, 0xd5d7f77fd757ULL);
    field(out, 156, 10, slotType);
}

uint32_t fragment(const Control& lc, unsigned part) {
    unsigned sum = 0;
    for (uint8_t b : lc) sum += b;
    sum %= 31;
    unsigned rows[8]{};
    unsigned cursor = 0;
    for (unsigned r = 0; r < 7; ++r) {
        unsigned word = 0;
        for (unsigned i = 0; i < (r < 2 ? 11u : 10u); ++i)
            word = (word << 1) | bit(lc.data(), cursor++);
        if (r >= 2) word = (word << 1) | ((sum >> (6 - r)) & 1u);
        rows[r] = encode(word, 0x13, true);
        rows[7] ^= rows[r];
    }
    // Each embedded LC fragment carries four complete columns.
    uint32_t result = 0;
    for (unsigned c = 0; c < 4; ++c)
        for (unsigned row : rows)
            result = (result << 1) | ((row >> (15 - 4 * part - c)) & 1u);
    return result;
}

void voice(Payload& out, const Control& lc, unsigned phase, const uint8_t* input) {
    if (input) {
        for (unsigned i = 0; i < 216; ++i)
            field(out, i < 108 ? i : i + 48, 1, bit(input, i));
    }
    if (phase == 0) {
        field(out, 108, 48, 0x7f7d5dd57dfdULL);
        return;
    }
    constexpr unsigned lcss[] = {0, 1, 3, 3, 2, 0};
    const unsigned emb = encode((color << 3) | lcss[phase], 0x139, true);
    field(out, 108, 8, emb >> 8);
    if (phase <= 4) field(out, 116, 32, fragment(lc, phase - 1));
    field(out, 148, 8, emb);
}
} // namespace

// One 55-byte DMRD datagram. Voice input is three consecutive 9-byte
// channel words. Header and terminator do not consume voice input.
extern "C" void burst(uint32_t src, uint32_t dst, uint32_t stream, uint32_t seq,
                      int end, const uint8_t* in, uint8_t* out,
                      uint32_t endpoint, uint8_t slot) {
    if (!out) return;
    Control lc{};
    bigEndian(lc.data() + 3, dst, 3);
    bigEndian(lc.data() + 6, src, 3);
    Payload payload{};
    unsigned flags = slot == 2 ? 0x80 : 0;
    if (end || seq == 0) {
        fullControl(payload, lc, end != 0);
        flags |= end ? 0x22 : 0x21;
    } else {
        const unsigned phase = (seq - 1) % 6;
        voice(payload, lc, phase, in);
        flags |= phase == 0 ? 0x10 : phase;
    }
    std::memcpy(out, "DMRD", 4);
    out[4] = static_cast<uint8_t>(seq);
    bigEndian(out + 5, src, 3);
    bigEndian(out + 8, dst, 3);
    bigEndian(out + 11, endpoint, 4);
    out[15] = static_cast<uint8_t>(flags);
    // Mobile stream ID is a little-endian opaque token.
    for (unsigned i = 0; i < 4; ++i)
        out[16 + i] = static_cast<uint8_t>(stream >> (8 * i));
    std::memcpy(out + 20, payload.data(), payload.size());
    out[53] = out[54] = 0;
}
