/* WoW Forever's one-shot, loopback-only Wine session handoff.
 * The token is received in memory and protected in the game's Wine prefix.
 * No credential is accepted in an argument, environment variable, or file.
 *
 * DroidDeck mode (no arguments): the helper sits next to the game client and looks for the files the
 * Android side leaves in that folder:
 *   wow-login.txt    "<port>\n<64 hex nonce>\n"  -> browser session to hand over, deleted after use
 *   wow-identity.txt "key=value" lines           -> Windows machine identity for the prefix's HKLM
 *   wow-bridge.log                                -> stage log, appended to
 * It then starts _forever_\Wow-ARM64.exe and waits for it, so the session (and the Wine desktop) lives as
 * long as the game.
 *
 * Compatibility mode (arguments): the wow-forever layout, `helper <request file> <game exe> [args...]`. */
#define WIN32_LEAN_AND_MEAN
#define _WIN32_WINNT 0x0601
#include <winsock2.h>
#include <windows.h>
#include <wincrypt.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <time.h>
#include "device_id.h"
#include "protocol.h"

#define PATH_CHARS 32768
#define IDENTITY_LIMIT 4096

static WCHAR helper_dir[PATH_CHARS];
static WCHAR game_exe[PATH_CHARS];
static WCHAR flavor_dir[PATH_CHARS];
static WCHAR login_path[PATH_CHARS];
static WCHAR identity_path[PATH_CHARS];
static WCHAR log_path[PATH_CHARS];
static WCHAR game_log_path[PATH_CHARS];

static BYTE entropy_bytes[16] = {
    0xc8, 0x76, 0xf4, 0xae, 0x4c, 0x95, 0x2e, 0xfe,
    0xf2, 0xfa, 0x0f, 0x54, 0x19, 0xc0, 0x9c, 0x43
};
static char device_json[BRIDGE_DEVICE_LIMIT];
static size_t device_used;
static int device_overflow;

/* Only device_id.c writes here. Wine's msvcrt vsnprintf returned zero bytes for
 * most format strings on ARM64, so the device JSON is assembled with explicit
 * appends instead of printf-family redirection. */
void bridge_device_reset(void) {
    device_used = 0;
    device_overflow = 0;
    device_json[0] = 0;
}

void bridge_device_append(const char *text, size_t length) {
    if (device_overflow) return;
    if (length > sizeof(device_json) - 1 - device_used) {
        device_overflow = 1;
        return;
    }
    memcpy(device_json + device_used, text, length);
    device_used += length;
    device_json[device_used] = 0;
}

static int copy_text(WCHAR *dst, size_t capacity, const WCHAR *src) {
    size_t length = wcslen(src);
    if (!capacity || length + 1 > capacity) return 0;
    memcpy(dst, src, (length + 1) * sizeof(WCHAR));
    return 1;
}

static int append_text(WCHAR *dst, size_t capacity, const WCHAR *src) {
    size_t used = wcslen(dst);
    size_t length = wcslen(src);
    if (used + length + 1 > capacity) return 0;
    memcpy(dst + used, src, (length + 1) * sizeof(WCHAR));
    return 1;
}

static int join_path(WCHAR *dst, size_t capacity, const WCHAR *dir, const WCHAR *name) {
    if (!copy_text(dst, capacity, dir)) return 0;
    if (!append_text(dst, capacity, L"\\")) return 0;
    return append_text(dst, capacity, name);
}

static int file_exists(const WCHAR *path) {
    DWORD attributes = GetFileAttributesW(path);
    return attributes != INVALID_FILE_ATTRIBUTES && !(attributes & FILE_ATTRIBUTE_DIRECTORY);
}

static int directory_exists(const WCHAR *path) {
    DWORD attributes = GetFileAttributesW(path);
    return attributes != INVALID_FILE_ATTRIBUTES && (attributes & FILE_ATTRIBUTE_DIRECTORY);
}

/* Strips the last path component: "C:\a\b.exe" -> "C:\a". */
static int parent_of(WCHAR *path) {
    WCHAR *separator = wcsrchr(path, L'\\');
    if (!separator || separator == path) return 0;
    *separator = 0;
    return 1;
}

/* The helper is a GUI-subsystem program, so its stderr is not captured. Keep a
 * short stage trail next to the client; the store page shows this file. */
static void write_log(const WCHAR *path, const char *line, int n) {
    HANDLE file = CreateFileW(path, GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return;
    LARGE_INTEGER size = {0};
    /* The store page shows this file; keep the last runs instead of growing forever. */
    if (GetFileSizeEx(file, &size) && size.QuadPart > 256 * 1024) {
        CloseHandle(file);
        file = CreateFileW(path, GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
        if (file == INVALID_HANDLE_VALUE) return;
    }
    SetFilePointer(file, 0, NULL, FILE_END);
    DWORD written = 0;
    WriteFile(file, line, (DWORD)n, &written, NULL);
    CloseHandle(file);
}

static void log_bridge(const char *message) {
    char line[512];
    int n = snprintf(line, sizeof(line), "%s\r\n", message);
    if (n <= 0) return;
    if (log_path[0]) write_log(log_path, line, n);
}

static void log_stage(const char *stage, int code) {
    char line[160];
    int n = snprintf(line, sizeof(line), "%s%s (%lu)", stage, code ? " failed" : "", (unsigned long)(code ? code : 0));
    if (n > 0) log_bridge(line);
}

static int has_space(const WCHAR *text) {
    return wcschr(text, L' ') != NULL;
}

static int read_config(const WCHAR *path, unsigned short *port, BYTE nonce[BRIDGE_NONCE_SIZE]) {
    BYTE bytes[128];
    DWORD count = 0;
    HANDLE file = CreateFileW(path, GENERIC_READ | DELETE, 0, NULL, OPEN_EXISTING,
                               FILE_FLAG_DELETE_ON_CLOSE, NULL);
    if (file == INVALID_HANDLE_VALUE) return 0;
    BOOL read = ReadFile(file, bytes, sizeof(bytes), &count, NULL);
    CloseHandle(file); /* The private bootstrap config is removed even when malformed. */
    int ok = read && bridge_parse_config(bytes, count, port, nonce);
    SecureZeroMemory(bytes, sizeof(bytes));
    return ok;
}

static int transfer(SOCKET peer, void *bytes, size_t length, int sending) {
    char *cursor = bytes;
    while (length) {
        int count = sending ? send(peer, cursor, (int)length, 0)
                            : recv(peer, cursor, (int)length, 0);
        if (count <= 0) return 0;
        cursor += count;
        length -= (size_t)count;
    }
    return 1;
}

static int send_frame(SOCKET peer, const void *bytes, uint32_t length) {
    BYTE header[4];
    bridge_encode_length(length, header);
    return transfer(peer, header, sizeof(header), 1) &&
           transfer(peer, (void *)bytes, length, 1);
}

static int receive_token(SOCKET peer, BYTE token[BRIDGE_TOKEN_LIMIT], DWORD *length) {
    BYTE header[4];
    if (!transfer(peer, header, sizeof(header), 0)) return 0;
    uint32_t size = bridge_decode_length(header);
    if (size == 0 || size > BRIDGE_TOKEN_LIMIT || !transfer(peer, token, size, 0) ||
        !bridge_printable_token(token, size)) return 0;
    *length = size;
    return 1;
}

/* "NAME\nREGION", or an empty frame when the Android side could not name a sole account. */
static int receive_account(SOCKET peer, char account[BRIDGE_ACCOUNT_LIMIT + 1], DWORD *length) {
    BYTE header[4];
    if (!transfer(peer, header, sizeof(header), 0)) return 0;
    uint32_t size = bridge_decode_length(header);
    if (size > BRIDGE_ACCOUNT_LIMIT) return 0;
    if (size && !transfer(peer, account, size, 0)) return 0;
    *length = size;
    return 1;
}

static int make_proof(const char *domain, const BYTE nonce[BRIDGE_NONCE_SIZE], BYTE proof[32]) {
    HCRYPTPROV provider = 0;
    HCRYPTHASH hash = 0;
    DWORD size = 32;
    int ok = CryptAcquireContextW(&provider, NULL, NULL, PROV_RSA_AES,
                                  CRYPT_VERIFYCONTEXT | CRYPT_SILENT) &&
             CryptCreateHash(provider, CALG_SHA_256, 0, 0, &hash) &&
             CryptHashData(hash, (const BYTE *)domain, (DWORD)strlen(domain), 0) &&
             CryptHashData(hash, nonce, BRIDGE_NONCE_SIZE, 0) &&
             CryptGetHashParam(hash, HP_HASHVAL, proof, &size, 0) && size == 32;
    if (hash) CryptDestroyHash(hash);
    if (provider) CryptReleaseContext(provider, 0);
    return ok;
}

static int remove_value(HKEY key, const char *name) {
    LONG result = RegDeleteValueA(key, name);
    return result == ERROR_SUCCESS || result == ERROR_FILE_NOT_FOUND;
}

/* The game starts as the account these values name; without one it asks in game, so an old pair must go. */
static int write_game_account(HKEY key, const char *account, DWORD length) {
    if (length == 0) return remove_value(key, "GAME_ACCOUNT") && remove_value(key, "REGION");
    const char *separator = memchr(account, '\n', length);
    if (!separator || separator == account) return 0;
    size_t name_length = (size_t)(separator - account);
    size_t region_length = length - name_length - 1;
    if (name_length > 64 || region_length != 2) return 0;
    for (size_t i = 0; i < name_length; i++)
        if (account[i] < 32 || account[i] >= 127) return 0;
    for (size_t i = 0; i < region_length; i++)
        if (account[name_length + 1 + i] < 'A' || account[name_length + 1 + i] > 'Z') return 0;
    char name[65];
    memcpy(name, account, name_length);
    name[name_length] = 0;
    return RegSetValueExA(key, "GAME_ACCOUNT", 0, REG_SZ, (const BYTE *)name, (DWORD)name_length + 1) == 0 &&
           RegSetValueExA(key, "REGION", 0, REG_SZ, (const BYTE *)(account + name_length + 1),
                          (DWORD)region_length + 1) == 0;
}

static int no_login_file(const WCHAR *directory) {
    WCHAR path[PATH_CHARS];
    if (!join_path(path, PATH_CHARS, directory, L"login.txt")) return 0;
    if (GetFileAttributesW(path) != INVALID_FILE_ATTRIBUTES) return 0;
    return GetLastError() == ERROR_FILE_NOT_FOUND;
}

/* ---- Machine identity ----------------------------------------------------------------------------------------
 * The prefix ships one fixed MachineGuid and install date, so every player looked like the same PC and Battle.net
 * rejected the login (BLZ51914400 / #57). Android generates a per-device identity; this writes it where Windows
 * keeps it (HKLM, i.e. the prefix's system.reg) plus C:'s volume serial for Wine's mount manager. */

static int read_bytes(const WCHAR *path, char *buffer, DWORD capacity, DWORD *length) {
    HANDLE file = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return 0;
    DWORD count = 0;
    BOOL ok = ReadFile(file, buffer, capacity - 1, &count, NULL);
    CloseHandle(file);
    if (!ok) return 0;
    buffer[count] = 0;
    *length = count;
    return 1;
}

static void copy_field(char *dst, size_t capacity, const char *src, size_t length) {
    if (!capacity) return;
    if (length + 1 > capacity) length = capacity - 1;
    memcpy(dst, src, length);
    dst[length] = 0;
}

static int reg_write_string(HKEY root, const char *key, const char *name, const char *value) {
    HKEY handle = NULL;
    if (RegCreateKeyExA(root, key, 0, NULL, 0, KEY_SET_VALUE, NULL, &handle, NULL)) return 0;
    LONG result = RegSetValueExA(handle, name, 0, REG_SZ, (const BYTE *)value, (DWORD)strlen(value) + 1);
    RegCloseKey(handle);
    return result == ERROR_SUCCESS;
}

static int reg_write_dword(HKEY root, const char *key, const char *name, DWORD value) {
    HKEY handle = NULL;
    if (RegCreateKeyExA(root, key, 0, NULL, 0, KEY_SET_VALUE, NULL, &handle, NULL)) return 0;
    LONG result = RegSetValueExA(handle, name, 0, REG_DWORD, (const BYTE *)&value, sizeof(value));
    RegCloseKey(handle);
    return result == ERROR_SUCCESS;
}

static void apply_identity(void) {
    char data[IDENTITY_LIMIT];
    DWORD length = 0;
    if (!read_bytes(identity_path, data, sizeof(data), &length)) {
        log_bridge("identity: wow-identity.txt missing");
        return;
    }
    char machine[64] = {0}, name[64] = {0}, serial[32] = {0};
    unsigned long install_date = 0;
    int has_date = 0;
    char *cursor = data;
    while (*cursor) {
        char *end = strchr(cursor, '\n');
        size_t line = end ? (size_t)(end - cursor) : strlen(cursor);
        while (line && cursor[line - 1] == '\r') line--;
        char *equals = memchr(cursor, '=', line);
        if (equals) {
            size_t key = (size_t)(equals - cursor);
            const char *value = equals + 1;
            size_t value_length = line - key - 1;
            if (key == strlen("machineGuid") && !strncmp(cursor, "machineGuid", key)) copy_field(machine, sizeof(machine), value, value_length);
            else if (key == strlen("computerName") && !strncmp(cursor, "computerName", key)) copy_field(name, sizeof(name), value, value_length);
            else if (key == strlen("volumeSerial") && !strncmp(cursor, "volumeSerial", key)) copy_field(serial, sizeof(serial), value, value_length);
            else if (key == strlen("installDate") && !strncmp(cursor, "installDate", key)) {
                char number[24];
                copy_field(number, sizeof(number), value, value_length);
                char *tail = NULL;
                unsigned long parsed = strtoul(number, &tail, 10);
                if (tail && *tail == 0 && parsed > 0 && parsed <= 0xffffffffUL) {
                    install_date = parsed;
                    has_date = 1;
                }
            }
        }
        if (!end) break;
        cursor = end + 1;
    }
    int ok = 1;
    if (machine[0]) ok &= reg_write_string(HKEY_LOCAL_MACHINE, "Software\\Microsoft\\Cryptography", "MachineGuid", machine);
    if (has_date) {
        ok &= reg_write_dword(HKEY_LOCAL_MACHINE, "Software\\Microsoft\\Windows NT\\CurrentVersion", "InstallDate", (DWORD)install_date);
        ok &= reg_write_dword(HKEY_LOCAL_MACHINE, "Software\\Wow6432Node\\Microsoft\\Windows NT\\CurrentVersion", "InstallDate", (DWORD)install_date);
    }
    if (name[0]) {
        /* wineboot also sets these from gethostname(); the DNS shim answers with the same name. */
        ok &= reg_write_string(HKEY_LOCAL_MACHINE, "System\\ControlSet001\\Control\\ComputerName\\ComputerName", "ComputerName", name);
        ok &= reg_write_string(HKEY_LOCAL_MACHINE, "System\\ControlSet001\\Services\\Tcpip\\Parameters", "Hostname", name);
        ok &= reg_write_string(HKEY_LOCAL_MACHINE, "System\\ControlSet001\\Services\\Tcpip\\Parameters", "NV Hostname", name);
    }
    /* The game's anti-tamper hashes the CPU identity; Wine leaves the ARM64 vendor/name blank and the client
     * stalls on "vendor: ?" without them. */
    ok &= reg_write_string(HKEY_LOCAL_MACHINE, "HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0", "VendorIdentifier", "Qualcomm");
    ok &= reg_write_string(HKEY_LOCAL_MACHINE, "HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0", "ProcessorNameString", "Qualcomm Oryon");
    if (serial[0] && strlen(serial) <= 16) {
        char line[24];
        int n = snprintf(line, sizeof(line), "%s\n", serial);
        if (n > 0) {
            HANDLE file = CreateFileW(L"C:\\.windows-serial", GENERIC_WRITE, 0, NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
            if (file != INVALID_HANDLE_VALUE) {
                DWORD written = 0;
                WriteFile(file, line, (DWORD)n, &written, NULL);
                CloseHandle(file);
            } else {
                ok = 0;
            }
        }
    }
    log_bridge(ok ? "identity: applied" : "identity: partially applied");
}

/* ---- Launch ------------------------------------------------------------------------------------------------ */

struct game_window {
    DWORD process;
    HWND window;
};

static BOOL CALLBACK find_game_window(HWND window, LPARAM parameter) {
    struct game_window *game = (struct game_window *)parameter;
    DWORD process = 0;
    GetWindowThreadProcessId(window, &process);
    if (process != game->process || !IsWindowVisible(window) || GetWindow(window, GW_OWNER)) return TRUE;
    game->window = window;
    return FALSE;
}

/* The game's window does not get the foreground when this helper starts it: the Wine desktop taskbar keeps it, and
 * the game holds its sign-in dialog back until the first tap. Hand the foreground to the game's window when it
 * appears, and keep it there for a few seconds while the game re-creates the window. */
static void focus_game(HANDLE process, DWORD process_id) {
    DWORD shown_at = 0;
    AllowSetForegroundWindow(process_id);
    for (int i = 0; i < 480; i++) {
        if (WaitForSingleObject(process, 250) != WAIT_TIMEOUT) return;
        struct game_window game = {process_id, NULL};
        EnumWindows(find_game_window, (LPARAM)&game);
        if (!game.window) continue;
        if (!shown_at) shown_at = GetTickCount();
        if (GetForegroundWindow() != game.window) SetForegroundWindow(game.window);
        if (GetTickCount() - shown_at > 10000) return;
    }
}

/* An ARM64 process can load only an AArch64 or ARM64X image. DroidDeck-Bionic-14.1-r85 ships an x86-64 DXVK under
 * dxvk/aarch64-windows and links it into the prefix's system32, so a native ARM64 client's LoadLibrary(dxgi.dll)
 * fails with ERROR_BAD_EXE_FORMAT and it gives up with "No suitable gpu found". In that case Wine's own d3d11/dxgi
 * (wined3d) are the pair that works; a real ARM64/ARM64X DXVK installed later is left alone. */
static int pe_machine_of(const WCHAR *path, WORD *machine) {
    HANDLE file = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_EXISTING,
                              FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return 0;
    BYTE header[512];
    DWORD read = 0;
    int ok = 0;
    if (ReadFile(file, header, sizeof(header), &read, NULL) && read >= 0x40) {
        DWORD offset = 0;
        memcpy(&offset, header + 0x3c, sizeof(offset));
        if (offset + 6 <= read) {
            memcpy(machine, header + offset + 4, sizeof(*machine));
            ok = 1;
        }
    }
    CloseHandle(file);
    return ok;
}

static int dxvk_unusable_in_arm64(void) {
    static const WCHAR suffix[] = L"\\pfx\\drive_c\\windows\\system32\\";
    static const WCHAR *const dlls[] = {L"dxgi.dll", L"d3d11.dll"};
    const char *compat = getenv("STEAM_COMPAT_DATA_PATH");
    if (!compat || compat[0] != '/') return 1;
    char narrow[4096];
    int n = snprintf(narrow, sizeof(narrow), "Z:%s", compat);
    if (n <= 0 || (size_t)n >= sizeof(narrow)) return 1;
    WCHAR base[4096];
    if (!MultiByteToWideChar(CP_UTF8, 0, narrow, -1, base, 4096)) return 1;
    for (size_t i = 0; base[i]; i++) if (base[i] == L'/') base[i] = L'\\';
    for (size_t i = 0; i < sizeof(dlls) / sizeof(dlls[0]); i++) {
        WCHAR path[4096];
        wcsncpy(path, base, 4095);
        path[4095] = 0;
        wcsncat(path, suffix, 4095 - wcslen(path));
        wcsncat(path, dlls[i], 4095 - wcslen(path));
        WORD machine = 0;
        if (!pe_machine_of(path, &machine)) return 1;
        if (machine != 0xaa64 && machine != 0xa64e) return 1;
    }
    return 0;
}

/* Wine's CreateProcessW does not strip quotes from the first token, and the game's loader fails on a quoted path:
 * pass the executable as lpApplicationName and keep the first command-line token bare (short path when needed).
 *
 * The game's own stdout/stderr is where DXVK and Wine report a failed D3D device ("unable to start 3D
 * acceleration" on screen, the reason only in the log), and a detached child has nowhere to write it. Append it to
 * wow-game.log next to this helper and point DXVK's log at the game folder as well. */
static int launch_game(const WCHAR *exe, const WCHAR *directory, const WCHAR *const *args, int arg_count,
                       PROCESS_INFORMATION *child) {
    WCHAR command[BRIDGE_COMMAND_LIMIT];
    WCHAR short_path[PATH_CHARS];
    const WCHAR *first = exe;
    command[0] = 0;
    if (has_space(exe)) {
        DWORD size = GetShortPathNameW(exe, short_path, PATH_CHARS);
        if (!size || size >= PATH_CHARS || has_space(short_path)) {
            log_bridge("launch: the game folder has a space and no short path");
            return 0;
        }
        first = short_path;
    }
    if (!copy_text(command, BRIDGE_COMMAND_LIMIT, first)) return 0;
    for (int i = 0; i < arg_count; i++)
        if (!bridge_append_argument(command, BRIDGE_COMMAND_LIMIT, args[i])) return 0;
    STARTUPINFOW startup = {.cb = sizeof(startup)};
    memset(child, 0, sizeof(*child));
    HANDLE game_log = INVALID_HANDLE_VALUE;
    if (game_log_path[0]) {
        SECURITY_ATTRIBUTES inheritable = {sizeof(inheritable), NULL, TRUE};
        game_log = CreateFileW(game_log_path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                               &inheritable, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
        if (game_log != INVALID_HANDLE_VALUE) {
            startup.dwFlags = STARTF_USESTDHANDLES;
            startup.hStdOutput = game_log;
            startup.hStdError = game_log;
            /* DXVK only says which Vulkan device it tried when it is told to keep a log. */
            SetEnvironmentVariableW(L"DXVK_LOG_PATH", helper_dir);
            SetEnvironmentVariableW(L"DXVK_LOG_LEVEL", L"info");
            SetEnvironmentVariableW(L"WINEDEBUG", L"-all,+debugstr,err+dxgi,err+d3d11,err+wined3d,err+winevulkan");
        }
    }
    /* Force Wine's own d3d11/dxgi only when the Proton's DXVK cannot load in this ARM64 client. Wine applies the
       last override for a name, so appending to the Proton's list makes ours win. */
    static const WCHAR builtin_3d[] = L"d3d11=b;dxgi=b";
    WCHAR overrides[4096];
    DWORD overrides_len = GetEnvironmentVariableW(L"WINEDLLOVERRIDES", overrides,
                                                  (DWORD)(sizeof(overrides) / sizeof(overrides[0])));
    size_t overrides_cap = sizeof(overrides) / sizeof(overrides[0]);
    if (!dxvk_unusable_in_arm64()) {
        log_bridge("launch: the Proton's ARM64 DXVK is kept");
    } else if (overrides_len == 0) {
        SetEnvironmentVariableW(L"WINEDLLOVERRIDES", builtin_3d);
    } else if ((size_t)overrides_len + 1 + wcslen(builtin_3d) + 1 <= overrides_cap) {
        overrides[overrides_len] = L';';
        memcpy(overrides + overrides_len + 1, builtin_3d, (wcslen(builtin_3d) + 1) * sizeof(WCHAR));
        SetEnvironmentVariableW(L"WINEDLLOVERRIDES", overrides);
    } else {
        log_bridge("launch: WINEDLLOVERRIDES too long; Wine's d3d11/dxgi not forced");
    }
    BOOL started = CreateProcessW(exe, command, NULL, NULL, game_log != INVALID_HANDLE_VALUE, DETACHED_PROCESS,
                                  NULL, directory, &startup, child);
    if (game_log != INVALID_HANDLE_VALUE) CloseHandle(game_log);
    if (!started) {
        char line[128];
        int n = snprintf(line, sizeof(line), "launch: CreateProcessW failed (%lu)", (unsigned long)GetLastError());
        if (n > 0) log_bridge(line);
        return 0;
    }
    log_bridge("launch: game output appended to wow-game.log; Wine's d3d11/dxgi forced");
    return 1;
}

static int run_game(const WCHAR *exe, const WCHAR *directory, const WCHAR *const *args, int arg_count) {
    PROCESS_INFORMATION child;
    if (!launch_game(exe, directory, args, arg_count, &child)) return 0;
    focus_game(child.hProcess, child.dwProcessId);
    /* The outer Wine launcher tracks this helper, so keep it alive for the game. */
    WaitForSingleObject(child.hProcess, INFINITE);
    CloseHandle(child.hThread);
    CloseHandle(child.hProcess);
    return 1;
}

/* ---- Session handoff ---------------------------------------------------------------------------------------- */

/* Returns 1 when the game was started and has exited, 0 when nothing was started (the caller may launch direct). */
static int handoff(const WCHAR *request_path, const WCHAR *game, const WCHAR *directory, const WCHAR *login_dir,
                   const WCHAR *const *args, int arg_count) {
    unsigned short port = 0;
    BYTE nonce[BRIDGE_NONCE_SIZE] = {0}, client_proof[32] = {0};
    BYTE server_proof[32] = {0}, received_proof[32] = {0};
    BYTE token[BRIDGE_TOKEN_LIMIT] = {0};
    DWORD token_size = 0;
    char account[BRIDGE_ACCOUNT_LIMIT + 1] = {0};
    DWORD account_size = 0;
    DATA_BLOB protected_token = {0};
    DATA_BLOB entropy = {sizeof(entropy_bytes), entropy_bytes};
    HKEY key = NULL;
    HANDLE mutex = NULL;
    SOCKET peer = INVALID_SOCKET;
    PROCESS_INFORMATION child = {0};
    int result = 2, winsock_started = 0, mutex_owned = 0, authenticated = 0, owns_token = 0, started = 0;

    if (!read_config(request_path, &port, nonce)) {
        log_bridge("session: no readable wow-login.txt");
        goto done;
    }

    /* The registry handoff is shared by all games in this Wine user/prefix.
     * Hold ownership until the child exits so one launch cannot replace another. */
    result = 3;
    mutex = CreateMutexW(NULL, FALSE, L"Local\\WoWForever.SessionBridge");
    if (!mutex) goto done;
    DWORD lock = WaitForSingleObject(mutex, 0);
    if (lock != WAIT_OBJECT_0 && lock != WAIT_ABANDONED) goto done;
    mutex_owned = 1;

    result = 4;
    WSADATA socket_data;
    if (WSAStartup(MAKEWORD(2, 2), &socket_data)) goto done;
    winsock_started = 1;
    peer = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (peer == INVALID_SOCKET) goto done;
    DWORD timeout = 15 * 60 * 1000;
    if (setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, (char *)&timeout, sizeof(timeout)) ||
        setsockopt(peer, SOL_SOCKET, SO_SNDTIMEO, (char *)&timeout, sizeof(timeout))) goto done;
    struct sockaddr_in address = {0};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(port);
    result = 5;
    if (connect(peer, (struct sockaddr *)&address, sizeof(address))) goto done;
    /* The game inherits the log handle only; never the session socket. */
    SetHandleInformation((HANDLE)peer, HANDLE_FLAG_INHERIT, 0);
    result = 6;
    if (!make_proof("WOW-SESSION-CLIENT-1", nonce, client_proof) ||
        !make_proof("WOW-SESSION-SERVER-1", nonce, server_proof)) goto done;
    SecureZeroMemory(nonce, sizeof(nonce));
    if (!transfer(peer, client_proof, sizeof(client_proof), 1) ||
        !transfer(peer, received_proof, sizeof(received_proof), 0) ||
        !bridge_equal_nonce(server_proof, received_proof)) goto done;
    authenticated = 1;
    SecureZeroMemory(client_proof, sizeof(client_proof));
    SecureZeroMemory(server_proof, sizeof(server_proof));
    SecureZeroMemory(received_proof, sizeof(received_proof));

    result = 7;
    if (pipe_device() || device_overflow || !device_used ||
        !send_frame(peer, device_json, (uint32_t)device_used)) goto done;
    SecureZeroMemory(device_json, sizeof(device_json));
    result = 8;
    if (!receive_token(peer, token, &token_size) ||
        !receive_account(peer, account, &account_size)) goto done;

    /* This client gives login.txt precedence over the launcher token path. */
    if (!no_login_file(login_dir)) {
        log_bridge("session: login.txt present; falling back to a direct launch");
        goto done;
    }

    result = 10;
    DATA_BLOB plaintext = {token_size, token};
    if (!CryptProtectData(&plaintext, NULL, &entropy, NULL, NULL,
                           CRYPTPROTECT_UI_FORBIDDEN, &protected_token)) goto done;
    SecureZeroMemory(token, sizeof(token));
    result = 11;
    if (RegCreateKeyExA(HKEY_CURRENT_USER,
        "Software\\Blizzard Entertainment\\Battle.net\\Launch Options\\WoW", 0, NULL,
        0, KEY_QUERY_VALUE | KEY_SET_VALUE, NULL, &key, NULL)) goto done;
    if (RegSetValueExA(key, "WEB_TOKEN", 0, REG_BINARY,
                       protected_token.pbData, protected_token.cbData)) goto done;
    owns_token = 1;
    SecureZeroMemory(protected_token.pbData, protected_token.cbData);
    LocalFree(protected_token.pbData);
    protected_token.pbData = NULL;
    char timestamp[32];
    time_t now = time(NULL);
    if (now < 0) goto done;
    snprintf(timestamp, sizeof(timestamp), "%lld", (long long)now);
    if (RegSetValueExA(key, "ACCOUNT_TS", 0, REG_SZ,
                       (BYTE *)timestamp, (DWORD)strlen(timestamp) + 1) ||
        !write_game_account(key, account, account_size) || RegFlushKey(key)) goto done;

    result = 12;
    /* No handles or credentials from the transport are inherited by the game. */
    if (!launch_game(game, directory, args, arg_count, &child)) goto done;
    started = 1;
    (void)send_frame(peer, "STARTED", 7);
    closesocket(peer);
    peer = INVALID_SOCKET;
    focus_game(child.hProcess, child.dwProcessId);
    /* The outer Wine launcher tracks this helper, so keep it alive for the game. */
    WaitForSingleObject(child.hProcess, INFINITE);
    result = 0;

done:
    SecureZeroMemory(nonce, sizeof(nonce));
    SecureZeroMemory(client_proof, sizeof(client_proof));
    SecureZeroMemory(server_proof, sizeof(server_proof));
    SecureZeroMemory(received_proof, sizeof(received_proof));
    SecureZeroMemory(token, sizeof(token));
    SecureZeroMemory(account, sizeof(account));
    SecureZeroMemory(device_json, sizeof(device_json));
    if (protected_token.pbData) {
        SecureZeroMemory(protected_token.pbData, protected_token.cbData);
        LocalFree(protected_token.pbData);
    }
    if (key) {
        if (owns_token) {
            remove_value(key, "WEB_TOKEN");
            remove_value(key, "ACCOUNT_TS");
            RegFlushKey(key);
        }
        RegCloseKey(key);
    }
    if (peer != INVALID_SOCKET) {
        if (result && authenticated) {
            char message[24];
            int length = snprintf(message, sizeof(message), "ERROR:%d", result);
            if (length > 0) (void)send_frame(peer, message, (uint32_t)length);
        }
        closesocket(peer);
    }
    if (child.hThread) CloseHandle(child.hThread);
    if (child.hProcess) CloseHandle(child.hProcess);
    if (winsock_started) WSACleanup();
    if (mutex_owned) ReleaseMutex(mutex);
    if (mutex) CloseHandle(mutex);
    if (result && !started) log_stage("session: stage", result);
    return started;
}

/* ---- Entry point -------------------------------------------------------------------------------------------- */

static int compatibility_mode(int argc, WCHAR **argv) {
    WCHAR directory[PATH_CHARS];
    if (argc < 3 || !copy_text(directory, PATH_CHARS, argv[2]) || !parent_of(directory)) return 2;
    const WCHAR *args[64];
    int count = argc - 3;
    if (count > 64) return 2;
    for (int i = 0; i < count; i++) args[i] = argv[i + 3];
    log_bridge("compatibility request mode");
    return handoff(argv[1], argv[2], directory, directory, args, count) ? 0 : 2;
}

int wmain(int argc, WCHAR **argv) {
    DWORD length = GetModuleFileNameW(NULL, helper_dir, PATH_CHARS);
    if (!length || length >= PATH_CHARS) return 2;
    if (!parent_of(helper_dir)) return 2;
    if (!join_path(flavor_dir, PATH_CHARS, helper_dir, L"_forever_") ||
        !join_path(game_exe, PATH_CHARS, flavor_dir, L"Wow-ARM64.exe") ||
        !join_path(login_path, PATH_CHARS, helper_dir, L"wow-login.txt") ||
        !join_path(identity_path, PATH_CHARS, helper_dir, L"wow-identity.txt") ||
        !join_path(log_path, PATH_CHARS, helper_dir, L"wow-bridge.log") ||
        !join_path(game_log_path, PATH_CHARS, helper_dir, L"wow-game.log")) return 2;
    {
        char started[96];
        int n = snprintf(started, sizeof(started), "started argc=%d", argc);
        if (n > 0) log_bridge(started);
    }
    if (argc >= 3) return compatibility_mode(argc, argv);

    if (!file_exists(game_exe) || !directory_exists(flavor_dir)) {
        log_bridge("launch: the client is missing from _forever_");
        return 2;
    }
    apply_identity();

    if (file_exists(login_path)) {
        const WCHAR *session_args[] = {L"-launcherlogin", L"-uid", L"wowf", L"-d3d11"};
        if (!no_login_file(flavor_dir)) {
            log_bridge("session: login.txt present; skipping the browser session");
        } else if (handoff(login_path, game_exe, flavor_dir, flavor_dir, session_args, 4)) {
            return 0;
        } else {
            log_bridge("session: handoff unavailable; starting without one");
        }
    }
    const WCHAR *direct_args[] = {L"-d3d11"};
    log_bridge("direct launch");
    return run_game(game_exe, flavor_dir, direct_args, 1) ? 0 : 2;
}
