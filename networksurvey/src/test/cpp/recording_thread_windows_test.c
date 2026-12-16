/* Run the production pthread worker against real Windows threads/files.
   Only the POSIX system-call surface is adapted; the recording logic is extracted unchanged. */
#include <stddef.h>
#include <stdint.h>
#include "../../main/cpp/diag_queue.h"
typedef _Atomic(int) atomic_int;
typedef _Atomic(unsigned) atomic_uint;
#define atomic_load(value) __c11_atomic_load(value, __ATOMIC_SEQ_CST)
#define atomic_store(value, next) __c11_atomic_store(value, next, __ATOMIC_SEQ_CST)
#define atomic_fetch_add(value, next) __c11_atomic_fetch_add(value, next, __ATOMIC_SEQ_CST)
#define DIAG_REC_LIMIT 24
#include "../../main/cpp/diag_recording.h"

#define WIN __declspec(dllimport)
WIN void AcquireSRWLockExclusive(void *);
WIN void ReleaseSRWLockExclusive(void *);
WIN int SleepConditionVariableSRW(void *, void *, unsigned long, unsigned long);
WIN void WakeConditionVariable(void *);
WIN void Sleep(unsigned long);
WIN void *CreateThread(void *, size_t, unsigned long (*)(void *), void *, unsigned long, unsigned long *);
WIN unsigned long WaitForSingleObject(void *, unsigned long);
WIN int CloseHandle(void *);
WIN uint64_t GetTickCount64(void);
WIN void *CreateFileA(const char *, unsigned long, unsigned long, void *, unsigned long, unsigned long, void *);
WIN int ReadFile(void *, void *, unsigned long, unsigned long *, void *);
WIN int WriteFile(void *, const void *, unsigned long, unsigned long *, void *);
WIN int GetFileSizeEx(void *, int64_t *);
WIN int SetFilePointerEx(void *, int64_t, int64_t *, unsigned long);
WIN int SetEndOfFile(void *);
WIN int FlushFileBuffers(void *);
WIN unsigned long GetLastError(void);
extern void *memcpy(void *, const void *, size_t);
extern void *memset(void *, int, size_t);
extern size_t strlen(const char *);
extern int strcmp(const char *, const char *);
extern char *strrchr(const char *, int);
extern int _snprintf(char *, size_t, const char *, ...);
#define snprintf _snprintf

typedef int uid_t;
typedef int gid_t;
typedef long long ssize_t;
typedef long long off_t;
typedef void *pthread_t;
typedef void *pthread_mutex_t;
typedef void *pthread_cond_t;
#define PTHREAD_MUTEX_INITIALIZER 0
#define PTHREAD_COND_INITIALIZER 0
struct timespec { int64_t tv_sec, tv_nsec; };
struct stat { int st_mode; off_t st_size; uid_t st_uid; gid_t st_gid; };
struct statvfs { uint64_t f_bavail, f_frsize; };
#define S_ISREG(mode) ((mode) == 1)
#define O_RDONLY 1
#define O_WRONLY 2
#define O_CREAT 4
#define O_EXCL 8
#define O_APPEND 16
#define O_NOFOLLOW 32
#define O_CLOEXEC 64
#define O_NONBLOCK 128
#define CLOCK_REALTIME 0
#define EINVAL 22
#define ENAMETOOLONG 36
#define EFBIG 27
#define ENOSPC 28
#define EOVERFLOW 75
#define EINTR 4
#define EIO 5
#define ENOENT 2
#define ENOBUFS 105
#define ENODATA 61
#define ENOTSUP 95
static int errno;
static atomic_int hold_sync;
static void *handles[64];
static pthread_mutex_t handle_lock;

static int64_t mono_ms(void) { return (int64_t)GetTickCount64(); }
static int64_t now_ms(void) { return 1800000000000LL + mono_ms(); }
static int clock_gettime(int clock, struct timespec *ts) {
    (void)clock;
    int64_t now = mono_ms();
    ts->tv_sec = now / 1000;
    ts->tv_nsec = (now % 1000) * 1000000;
    return 0;
}
static void pthread_mutex_lock(pthread_mutex_t *lock) { AcquireSRWLockExclusive(lock); }
static void pthread_mutex_unlock(pthread_mutex_t *lock) { ReleaseSRWLockExclusive(lock); }
static void pthread_cond_signal(pthread_cond_t *cv) { WakeConditionVariable(cv); }
static void pthread_cond_wait(pthread_cond_t *cv, pthread_mutex_t *lock) {
    SleepConditionVariableSRW(cv, lock, 0xffffffff, 0);
}
static void pthread_cond_timedwait(pthread_cond_t *cv, pthread_mutex_t *lock, const struct timespec *ts) {
    int64_t left = ts->tv_sec * 1000 + ts->tv_nsec / 1000000 - mono_ms();
    SleepConditionVariableSRW(cv, lock, left > 0 ? (unsigned long)left : 0, 0);
}
static void *(*thread_entry)(void *);
static unsigned long thread_main(void *argument) { thread_entry(argument); return 0; }
static int pthread_create(pthread_t *thread, void *attr, void *(*entry)(void *), void *argument) {
    (void)attr;
    thread_entry = entry;
    /* Freestanding builds have no CRT stack-probe helper; commit the test stack up front. */
    *thread = CreateThread(0, 2 * 1024 * 1024, thread_main, argument, 0, 0);
    return *thread ? 0 : 5;
}
static void pthread_join(pthread_t thread, void **result) {
    (void)result;
    WaitForSingleObject(thread, 0xffffffff);
    CloseHandle(thread);
}
static int os_error(void) {
    unsigned long error = GetLastError();
    errno = error == 2 || error == 3 ? 2 : error == 80 || error == 183 ? 17 : error == 112 ? 28 : 5;
    return -1;
}
static int open(const char *path, int flags, ...) {
    void *handle = CreateFileA(path, flags & O_WRONLY ? 0x40000000 : 0x80000000, 7, 0,
                              flags & O_EXCL ? 1 : flags & O_CREAT ? 4 : 3, 0x80, 0);
    if (handle == (void *)-1) return os_error();
    if (flags & O_APPEND) SetFilePointerEx(handle, 0, 0, 2);
    pthread_mutex_lock(&handle_lock);
    int fd;
    for (fd = 1; fd < 64 && handles[fd]; fd++) {}
    if (fd < 64) handles[fd] = handle;
    pthread_mutex_unlock(&handle_lock);
    if (fd == 64) { CloseHandle(handle); errno = 24; return -1; }
    return fd;
}
static int close(int fd) {
    int ok = CloseHandle(handles[fd]);
    pthread_mutex_lock(&handle_lock);
    handles[fd] = 0;
    pthread_mutex_unlock(&handle_lock);
    return ok ? 0 : os_error();
}
static ssize_t read(int fd, void *data, size_t count) {
    unsigned long done;
    return ReadFile(handles[fd], data, (unsigned long)count, &done, 0) ? done : os_error();
}
static ssize_t write(int fd, const void *data, size_t count) {
    while (atomic_load(&hold_sync)) Sleep(2);
    unsigned long done;
    return WriteFile(handles[fd], data, (unsigned long)count, &done, 0) ? done : os_error();
}
static int fstat(int fd, struct stat *info) {
    int64_t size;
    if (!GetFileSizeEx(handles[fd], &size)) return os_error();
    info->st_mode = 1;
    info->st_size = size;
    info->st_uid = info->st_gid = 1000;
    return 0;
}
static int fstatvfs(int fd, struct statvfs *space) {
    (void)fd;
    space->f_bavail = 1024 * 1024;
    space->f_frsize = 4096;
    return 0;
}
static int ftruncate(int fd, off_t size) {
    return SetFilePointerEx(handles[fd], size, 0, 0) && SetEndOfFile(handles[fd]) ? 0 : os_error();
}
static int fchown(int fd, uid_t uid, gid_t gid) { (void)fd; (void)uid; (void)gid; return 0; }
static ssize_t fgetxattr(int fd, const char *name, void *out, size_t size) {
    (void)fd; (void)name; (void)out; (void)size; errno = ENOTSUP; return -1;
}
static int fsetxattr(int fd, const char *name, const void *data, size_t size, int flags) {
    (void)fd; (void)name; (void)data; (void)size; (void)flags; return 0;
}
static int fsync(int fd) {
    while (atomic_load(&hold_sync)) Sleep(2);
    return FlushFileBuffers(handles[fd]) ? 0 : os_error();
}
static void qmdl_request_mask(int enabled) { (void)enabled; }

#include "recording_thread_under_test.inc"

__declspec(dllexport) void record_start(const char *path) { qmdl_start(path); }
__declspec(dllexport) void record_emit(unsigned count) {
    uint8_t record[12] = { 12, 0, 0xc0, 0xb0 };
    for (unsigned i = 1; i <= count; i++) {
        record[11] = (uint8_t)i;
        qmdl_submit_sim(record, sizeof record, (int)(i % 3));
    }
}
__declspec(dllexport) void record_stop(void) { qmdl_stop(1); }
__declspec(dllexport) void record_hold_sync(int hold) { atomic_store(&hold_sync, hold); }
__declspec(dllexport) void record_shutdown(void) { qmdl_shutdown(); }
__declspec(dllexport) int64_t record_value(int key) {
    pthread_mutex_lock(&g_record_mu);
    int64_t value = key == 0 ? g_record_status.state : key == 1 ? g_record_status.error :
        key == 2 ? (int64_t)g_record_status.bytes : key == 3 ? (int64_t)g_record_status.packets :
        key == 4 ? g_record_status.segment : key == 5 ? g_record_busy :
        key == 6 ? (int64_t)g_record_queue.dropped : key == 7 ? g_record_queue.high_water :
        key == 8 ? atomic_load(&g_qmdl_active) : g_record_status.file_open;
    pthread_mutex_unlock(&g_record_mu);
    return value;
}
