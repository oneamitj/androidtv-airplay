// C wrapper around Apple's ALAC decoder (Apache-2.0, github.com/macosforge/alac) for AirPlay audio (ct=2).
#include <stdint.h>
#include <string.h>
#include "ALACDecoder.h"
#include "ALACBitUtilities.h"

static ALACDecoder *g_dec = nullptr;

extern "C" int alac_wrap_init(void) {
    if (g_dec) return 0;
    // ALACSpecificConfig for AirPlay: 352 frames, 16 bit, pb 40, mb 10, kb 14, 2 ch, maxRun 255, 44100 Hz.
    uint8_t cookie[24] = {0x00, 0x00, 0x01, 0x60, 0x00, 0x10, 0x28, 0x0a, 0x0e, 0x02, 0x00, 0xff,
                          0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xac, 0x44};
    ALACDecoder *d = new ALACDecoder();
    if (d->Init(cookie, sizeof(cookie)) != 0) { delete d; return -1; }
    g_dec = d;
    return 0;
}

/** Decodes one ALAC packet into interleaved 16-bit PCM. Returns the PCM byte count, or -1. */
extern "C" int alac_wrap_decode(const unsigned char *in, int len, unsigned char *out, int out_cap) {
    if (!g_dec && alac_wrap_init() != 0) return -1;
    uint32_t frames = 0;
    BitBuffer bits;
    BitBufferInit(&bits, (uint8_t *) in, (uint32_t) len);
    if (out_cap < 352 * 2 * 2) return -1;
    if (g_dec->Decode(&bits, out, 352, 2, &frames) != 0) return -1;
    return (int) frames * 2 * 2;
}
