#include <dns_sd.h>
#include <poll.h>
#include <string.h>
#include <time.h>
#include <stdint.h>

typedef struct {
    uint8_t *out;
    const char *name;
    int cap, used, done, type;
} Query;

static void record(DNSServiceRef ref, DNSServiceFlags flags,uint32_t index,
    DNSServiceErrorType error,const char *name,uint16_t type,uint16_t cls,
    uint16_t size,const void *bytes,uint32_t ttl,void *ctx) {
    Query *q = ctx;
    if (q->done) return;
    if (error) {q->done = error == kDNSServiceErr_NoSuchRecord ? 1 : -1;return;}
    if (!name || strcasecmp(q->name,name) || !(flags & kDNSServiceFlagsAdd) ||
        type != q->type || cls != kDNSServiceClass_IN || !bytes || !size ||
        q->used + 2 + size > q->cap) {q->done=-2;return;}
    q->out[q->used++] = size >> 8;
    q->out[q->used++] = size & 255;
    memcpy(q->out+q->used,bytes,size);
    q->used += size;
    if (!(flags & kDNSServiceFlagsMoreComing)) q->done=1;
}

// Called only on a worker queue. No long-lived DNS subscriptions.
int node_records(const char *name,int type,uint8_t *out,int capacity) {
    DNSServiceRef ref = NULL;
    Query q={out,name,capacity,0,0,type};
    if (DNSServiceQueryRecord(&ref,0,0,name,type,kDNSServiceClass_IN,record,&q)) return -1;
    struct pollfd fd={DNSServiceRefSockFD(ref),POLLIN,0};
    uint64_t start=clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    while (!q.done && fd.fd>=0) {
        int remaining=3500-(int)((clock_gettime_nsec_np(CLOCK_UPTIME_RAW)-start)/1000000);
        if (remaining<=0 || poll(&fd,1,remaining)<=0 || !(fd.revents&POLLIN) ||
            DNSServiceProcessResult(ref)) break;
    }
    DNSServiceRefDeallocate(ref);
    return q.done==1 ? q.used : (q.done==-2 ? -2 : -1);
}
