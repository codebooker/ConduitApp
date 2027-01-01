#include <stdint.h>
#include <stddef.h>
int32_t conduit_encode49(void *,const int16_t *,uint8_t *);
int32_t conduit_pack49(const uint8_t *,uint8_t *);
int32_t conduit_unpack49(const uint8_t *,uint8_t *);
static inline void packVoiceWord(const uint8_t *bits,uint8_t *word){ conduit_pack49(bits,word); }
static inline int unpackVoiceWord(const uint8_t *word,uint8_t *bits){ return conduit_unpack49(word,bits); }
void burst(uint32_t src,uint32_t dst,uint32_t stream,uint32_t seq,int end,const uint8_t *in,uint8_t *out,uint32_t endpoint,uint8_t slot);
void *rx_create(void);
void *rx_create_lighter_m17(void);
void rx_destroy(void *state);
void rx_star_trim(void *state, const int16_t *input, int16_t *output);
void rx_apply(void *state, int16_t *input, int16_t *output, uint8_t voiceMask, int concealed);
void rx_m17_3200(void *state, int16_t *input, int16_t *output, uint8_t voiceMask);
void rx_iax_run(void *state, int16_t *input, int16_t *output, int at, int count, int repaired);
void rx_soften_m17(int16_t *pcm);
void conduit_p25_listen(void*, int16_t*, int32_t);
int32_t conduit_p25_finish(void*, int16_t*);
void *imbe_make(void);
void imbe_release(void *instance);
void imbe_compress(void *instance,int16_t *pcm,uint8_t *bits);
void imbe_expand(void *instance,int16_t *pcm,uint8_t *bits);
char *conduit_words(const char *model, const char *file);
void *m17_make(int high,int lighter);
void m17_release(void *p);
void m17_compress(void *p,const int16_t *pcm,uint8_t *bits);
void m17_expand(void *p,int16_t *pcm,const uint8_t *bits);
void replay_clarity(int16_t *pcm,int count);
#include "../Voice/gsm/inc/gsm.h"
int node_records(const char *name,int type,uint8_t *out,int capacity);

// EchoLink Direct runs two connected UDP sockets. Bounded wall-clock age
// includes sleep. Media also needs Mach ticks for the exact resume boundary.
#include <sys/socket.h>
#include <sys/time.h>
#include <string.h>
static inline ssize_t echo_read_datagram(int fd, void *data, size_t size, int *age_ms, uint64_t *arrival) {
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(struct timeval)) + CMSG_SPACE(sizeof(uint64_t))]; } ancillary;
    struct iovec iov = { data, size };
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = ancillary.bytes;
    msg.msg_controllen = sizeof(ancillary.bytes);
    *age_ms = 0;
    *arrival = 0;
    ssize_t n = recvmsg(fd, &msg, 0);
    if (n <= 0) return n;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg,c)) {
        if (c->cmsg_level != SOL_SOCKET) continue;
        if (c->cmsg_type == SCM_TIMESTAMP_MONOTONIC && c->cmsg_len >= CMSG_LEN(sizeof(*arrival))) {
            memcpy(arrival, CMSG_DATA(c), sizeof(*arrival));
            continue;
        }
        if (c->cmsg_type != SCM_TIMESTAMP ||
            c->cmsg_len < CMSG_LEN(sizeof(struct timeval))) continue;
        struct timeval at, now;
        memcpy(&at, CMSG_DATA(c), sizeof(at));
        if (gettimeofday(&now, NULL) == 0) {
            int64_t us = (now.tv_sec - at.tv_sec) * 1000000LL + now.tv_usec - at.tv_usec;
            *age_ms = us < 0 || us >= 50000000 ? 50000 : (int)(us / 1000);
        }
    }
    return n;
}

// Conduit mobile voice. One handle per direction and call.
void *conduit_r2_trial_new(void);
void conduit_r2_trial_free(void *);
int32_t conduit_r2_trial_word(void *,const int16_t *,uint8_t *);
void *conduit_r2_star_new(void);
void conduit_r2_star_free(void *);
int32_t conduit_r2_star_word(void *,const int16_t *,uint8_t *);
void *conduit_r2_rx_init(uint8_t);
void conduit_r2_rx_drop(void *);
void conduit_r2_rx_frame(void *,const uint8_t *,size_t,int16_t *);
