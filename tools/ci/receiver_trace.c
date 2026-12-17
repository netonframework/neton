#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <execinfo.h>
#include <signal.h>
#include <unistd.h>
static void report(int sig) {
    void *frames[48];
    int count = backtrace(frames, 48);
    for(int i=0;i<count;i++){
        Dl_info info = {0};
        dladdr(frames[i], &info);
        dprintf(2,"TRACE %p %p\n", frames[i], (void*)((char*)frames[i]-(char*)info.dli_fbase));
    }
    _exit(128 + sig);
}
__attribute__((constructor)) static void setup(void) {
    signal(SIGSEGV, report);
}
