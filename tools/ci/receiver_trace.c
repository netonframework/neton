#include <execinfo.h>
#include <signal.h>
#include <unistd.h>
static void report(int sig) {
    void *frames[48];
    int count = backtrace(frames, 48);
    backtrace_symbols_fd(frames, count, STDERR_FILENO);
    _exit(128 + sig);
}
__attribute__((constructor)) static void setup(void) {
    signal(SIGSEGV, report);
}
