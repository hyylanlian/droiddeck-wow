/*
 * Two CRT entries this helper's startup needs are described by the
 * aarch64-w64-mingw32 sysroot's msvcrt import library as "ordinal 0" imports
 * without a name. Wine binds those to its unimplemented-function stub, so the
 * process aborts the first time the CRT calls one - on device that was
 *
 *   wine: Call from 0000005FFFE3A2AC to unimplemented function msvcrt.dll.0, aborting
 *
 * right after `setvbuf`, before the game could start.
 *
 * Defining both here makes the linker resolve the CRT's references inside this
 * image, so the helper imports only named msvcrt functions:
 *   - `_crt_atexit` is what `__tmainCRTStartup` registers `safe_flush` with;
 *   - `__imp___msvcrt_exit` is the pointer `exit()` calls after `_cexit`.
 * None of this program's own code calls `exit()`, so a terminating stub is
 * enough for the second one; the registered handlers are kept for parity.
 */

void _exit(int status);

static void (*atexit_handlers[8])(void);
static int atexit_handler_count;

int _crt_atexit(void (*fn)(void)) {
    if (fn != 0 && atexit_handler_count < (int)(sizeof atexit_handlers / sizeof atexit_handlers[0])) {
        atexit_handlers[atexit_handler_count++] = fn;
    }
    return 0;
}

static void exit_now(void) {
    _exit(0);
}

void (*__imp___msvcrt_exit)(void) = exit_now;
