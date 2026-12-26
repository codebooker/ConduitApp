GSM 06.10 from https://www.quut.com/gsm/gsm-1.0.24.tar.gz
(SHA-256 a3c40c6471928383f4abfcb2e8f24012a1f562be2f17b8d672145d5986681a92).
See COPYRIGHT for authors, permission and warranty terms.
This subset includes the full-rate encoder and decoder. The internal longword
types use 32-bit integers on arm64. Whitespace is normalized and disabled
config lines omitted. Relay adds the JNI wrapper.
The iOS build calls the C API from Swift and renames lpc.c to gsm_lpc.c to avoid an object file collision with Codec2.
