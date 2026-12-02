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
#include "probe_blob.h"
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <time.h>
#include "device_id.h"
#include "protocol.h"

/* Pure-ARM64 DXVK embedded by dxvk_blob.S. */
extern const unsigned char dxgi_dll_image[];
extern const unsigned char dxgi_dll_image_end[];
extern const unsigned char d3d11_dll_image[];
extern const unsigned char d3d11_dll_image_end[];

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

/* Drops the launcher token and its timestamp after the launch they were stored for. */
static void clear_session_token(void) {
    HKEY key = NULL;
    if (RegOpenKeyExA(HKEY_CURRENT_USER,
        "Software\\Blizzard Entertainment\\Battle.net\\Launch Options\\WoW", 0, KEY_SET_VALUE, &key)) return;
    remove_value(key, "WEB_TOKEN");
    remove_value(key, "ACCOUNT_TS");
    RegFlushKey(key);
    RegCloseKey(key);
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

/* An ARM64 process can load only an AArch64 or ARM64X image. DroidDeck-Bionic-14.1-r85 ships an x86-64 DXVK with
 * the Proton, so a native ARM64 client's LoadLibrary(dxgi.dll) fails with ERROR_BAD_EXE_FORMAT and it gives up
 * with "No suitable gpu found". Wine's own ARM64 d3d11/dxgi (wined3d) are the pair that works; a real
 * ARM64/ARM64X DXVK installed later is left alone. */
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

static int system_dir(WCHAR *buffer) {
    UINT size = GetSystemDirectoryW(buffer, PATH_CHARS);
    return size > 0 && size < PATH_CHARS;
}

static void log_wide(const char *tag, const WCHAR *path) {
    char narrow[PATH_CHARS];
    if (WideCharToMultiByte(CP_UTF8, 0, path, -1, narrow, sizeof(narrow), NULL, NULL) <= 0) return;
    char line[PATH_CHARS + 128];
    snprintf(line, sizeof(line), "%s%s", tag, narrow);
    log_bridge(line);
}

static int wide_from_path(const char *path, WCHAR *out) {
    char z[PATH_CHARS];
    int n = snprintf(z, sizeof(z), "%s%s", path[0] == '/' ? "Z:" : "", path);
    if (n <= 0 || (size_t)n >= sizeof(z)) return 0;
    if (!MultiByteToWideChar(CP_UTF8, 0, z, -1, out, PATH_CHARS)) return 0;
    for (size_t i = 0; out[i]; i++) if (out[i] == L'/') out[i] = L'\\';
    return 1;
}

/* Steam's tool paths are guest paths (/root/..., /usr/...) in the no-proot runtime; they live under DDNATV_ROOT on
 * the Android side, which is what Wine's Z: can open. Z: and other absolute Windows paths pass through. */
static void guest_path_to_android(const char *path, char *out, size_t capacity) {
    char root[PATH_CHARS];
    size_t root_len = 0;
    int android = !strncmp(path, "/data/", 6) || !strncmp(path, "/storage/", 9) ||
                  !strncmp(path, "/sdcard/", 8) || !strncmp(path, "/system/", 8) ||
                  !strncmp(path, "/apex/", 6) || !strncmp(path, "/vendor/", 8);
    if (path[0] == '/' && !android && GetEnvironmentVariableA("DDNATV_ROOT", root, sizeof(root)))
        root_len = strlen(root);
    if (root_len && strncmp(path, root, root_len) != 0)
        snprintf(out, capacity, "%s%s", root, path);
    else
        snprintf(out, capacity, "%s", path);
}

static int dxvk_unusable_in_arm64(void) {
    static const WCHAR *const dlls[] = {L"dxgi.dll", L"d3d11.dll"};
    WCHAR dir[PATH_CHARS];
    if (!system_dir(dir)) return 0;
    for (size_t i = 0; i < sizeof(dlls) / sizeof(dlls[0]); i++) {
        WCHAR path[PATH_CHARS];
        wcsncpy(path, dir, PATH_CHARS - 1);
        path[PATH_CHARS - 1] = 0;
        size_t len = wcslen(path);
        if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
        wcsncat(path, dlls[i], PATH_CHARS - 1 - wcslen(path));
        WORD machine = 0;
        if (pe_machine_of(path, &machine) && machine != 0xaa64 && machine != 0xa64e) return 1;
    }
    return 0;
}

/* Wine's DLL overrides did not reach the child on the device (the client kept loading the x86-64 DXVK with
 * WINEDLLOVERRIDES=…;d3d11=b;dxgi=b set), so retire the wrong-arch files themselves and keep a .x64-broken copy. */
static int retire_if_wrong_arch(const WCHAR *path, const char *where, const char *dll) {
    WORD machine = 0;
    if (!pe_machine_of(path, &machine)) return 0;
    char line[PATH_CHARS + 128];
    if (machine == 0xaa64 || machine == 0xa64e) {
        snprintf(line, sizeof(line), "launch: %s in %s is ARM64; kept", dll, where);
        log_bridge(line);
        return 0;
    }
    WCHAR backup[PATH_CHARS + 16];
    wcsncpy(backup, path, PATH_CHARS - 1);
    backup[PATH_CHARS - 1] = 0;
    wcsncat(backup, L".x64-broken", PATH_CHARS + 15 - wcslen(backup));
    BOOL moved = MoveFileExW(path, backup, MOVEFILE_REPLACE_EXISTING);
    snprintf(line, sizeof(line), "launch: %s in %s is %s; Wine's ARM64 builtin takes over",
             dll, where, machine == 0x8664 ? "x86-64 (0x8664)" : "not ARM64");
    log_bridge(line);
    return moved;
}

/* Wine's dxgi answers IDXGIAdapter::CheckInterfaceSupport(ID3D11Device) with DXGI_ERROR_UNSUPPORTED for everything
 * but the D3D10 interfaces, so the client marks the adapter dx11:false and exits with "No suitable gpu found".
 * Both adapter implementations are rewritten to return S_OK (and the same high UMD version DXVK reports) before the
 * client starts. The file is patched in place, so a later launch finds the stub already there. */
static const BYTE dxgi_d3d10_1_guid[16] = {
    0x8f, 0x4c, 0x7e, 0x9b, 0x2c, 0x34, 0x06, 0x41, 0xa1, 0x9f, 0x4f, 0x27, 0x04, 0xf6, 0x89, 0xf0};
static const BYTE dxgi_ok_stub[28] = {
    0x00, 0x00, 0x80, 0x52, /* mov w0, #0 */
    0xa2, 0x00, 0x00, 0xb4, /* cbz x2, +20 */
    0xe3, 0xe1, 0x84, 0xd2, /* movz x3, #0x270f */
    0x63, 0x0c, 0xa0, 0xf2, /* movk x3, #0x63, lsl 16 */
    0x63, 0x04, 0xe0, 0xf2, /* movk x3, #0x23, lsl 48 */
    0x43, 0x00, 0x00, 0xf9, /* str x3, [x2] */
    0xc0, 0x03, 0x5f, 0xd6  /* ret */
};

typedef struct {
    char name[9];
    DWORD va, vsz, rsz, ptr;
} pe_part;

static DWORD le32(const BYTE *p) {
    return (DWORD)p[0] | (DWORD)p[1] << 8 | (DWORD)p[2] << 16 | (DWORD)p[3] << 24;
}

static WORD le16(const BYTE *p) { return (WORD)(p[0] | p[1] << 8); }

static int pe_split(const BYTE *b, DWORD size, pe_part *parts, int capacity, int *count) {
    if (size < 0x40 || b[0] != 'M' || b[1] != 'Z') return 0;
    DWORD pe = le32(b + 0x3c);
    if (pe + 24 > size || le32(b + pe) != 0x00004550) return 0;
    if (le16(b + pe + 4) != 0xaa64) return 0;
    int n = le16(b + pe + 6);
    WORD opt = le16(b + pe + 20);
    DWORD table = pe + 24 + opt;
    if (n < 1 || n > capacity || table + (DWORD)n * 40 > size) return 0;
    for (int i = 0; i < n; i++) {
        const BYTE *s = b + table + (DWORD)i * 40;
        memset(&parts[i], 0, sizeof(parts[i]));
        memcpy(parts[i].name, s, 8);
        parts[i].vsz = le32(s + 8);
        parts[i].va = le32(s + 12);
        parts[i].rsz = le32(s + 16);
        parts[i].ptr = le32(s + 20);
    }
    *count = n;
    return 1;
}

static pe_part *pe_find(pe_part *parts, int count, const char *name) {
    for (int i = 0; i < count; i++)
        if (!strncmp(parts[i].name, name, 8)) return &parts[i];
    return NULL;
}

static int pe_off_to_rva(pe_part *parts, int count, DWORD off, DWORD *rva) {
    for (int i = 0; i < count; i++) {
        if (off >= parts[i].ptr && off < parts[i].ptr + parts[i].rsz) {
            *rva = parts[i].va + (off - parts[i].ptr);
            return 1;
        }
    }
    return 0;
}

static int pe_rva_to_off(pe_part *parts, int count, DWORD rva, DWORD *off) {
    for (int i = 0; i < count; i++) {
        if (rva >= parts[i].va && rva < parts[i].va + parts[i].rsz) {
            *off = parts[i].ptr + (rva - parts[i].va);
            return 1;
        }
    }
    return 0;
}

static DWORD pe_function_start(pe_part *parts, int count, const BYTE *b, DWORD rva) {
    pe_part *pdata = pe_find(parts, count, ".pdata");
    if (!pdata) return 0;
    DWORD best = 0;
    for (DWORD k = 0; k + 8 <= pdata->rsz; k += 8) {
        DWORD begin = le32(b + pdata->ptr + k);
        if (begin && begin <= rva && begin > best) best = begin;
    }
    return best;
}

/* The client's failing call returns DXGI_ERROR_UNSUPPORTED; only CheckInterfaceSupport materialises that value. */
static int dxgi_function_matches(pe_part *parts, int count, const BYTE *b, DWORD start) {
    pe_part *text = pe_find(parts, count, ".text");
    DWORD off;
    if (!text || !pe_rva_to_off(parts, count, start, &off)) return 0;
    DWORD end = off + 0x1000;
    if (end > text->ptr + text->rsz) end = text->ptr + text->rsz;
    for (DWORD p = off; p + 8 <= end; p += 4)
        if (le32(b + p) == 0x52800080 && le32(b + p + 4) == 0x72b10f40) return 1;
    return 0;
}

/* Returns the number of functions rewritten; 0 also covers "not the adapter implementation" and I/O failures. */
static int patch_dxgi_file(const WCHAR *path) {
    HANDLE file = CreateFileW(path, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE,
                              NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return 0;
    LARGE_INTEGER size64;
    if (!GetFileSizeEx(file, &size64) || size64.QuadPart <= 0 || size64.QuadPart > 16 * 1024 * 1024) {
        CloseHandle(file);
        return 0;
    }
    DWORD size = (DWORD)size64.QuadPart;
    BYTE *bytes = malloc(size);
    if (!bytes) {
        CloseHandle(file);
        return 0;
    }
    DWORD got = 0;
    while (got < size) {
        DWORD chunk = 0;
        if (!ReadFile(file, bytes + got, size - got, &chunk, NULL) || !chunk) break;
        got += chunk;
    }
    int patched = 0, targets = 0;
    pe_part parts[24];
    int count = 0;
    if (got == size && pe_split(bytes, size, parts, 24, &count)) {
        pe_part *text = pe_find(parts, count, ".text");
        DWORD guids[4];
        int nguids = 0;
        if (text)
            for (DWORD i = 0; i + 16 <= size && nguids < 4; i++)
                if (!memcmp(bytes + i, dxgi_d3d10_1_guid, 16) &&
                    pe_off_to_rva(parts, count, i, &guids[nguids]))
                    nguids++;
        DWORD starts[8];
        int nstarts = 0;
        for (DWORD i = 0; text && nguids && i + 16 <= text->rsz; i += 4) {
            DWORD ins = le32(bytes + text->ptr + i);
            if ((ins & 0x9f000000) != 0x90000000) continue;
            DWORD rd = ins & 0x1f;
            DWORD imm = ((ins >> 5) & 0x7ffff) << 2 | ((ins >> 29) & 3);
            if (imm & 0x100000) imm -= 0x200000;
            unsigned long long page =
                ((text->va + i) & ~0xfffULL) + ((unsigned long long)(long long)imm << 12);
            for (int j = 1; j <= 3; j++) {
                DWORD at = i + 4 * (DWORD)j;
                if (at + 4 > text->rsz) break;
                DWORD add = le32(bytes + text->ptr + at);
                if ((add & 0xff000000) != 0x91000000 || ((add >> 5) & 0x1f) != rd) continue;
                DWORD addr = (DWORD)(page + ((add >> 10) & 0xfff) * (((add >> 22) & 1) ? 0x1000u : 1u));
                for (int g = 0; g < nguids; g++) {
                    if (addr != guids[g]) continue;
                    DWORD fn = pe_function_start(parts, count, bytes, text->va + at);
                    if (!fn) continue;
                    int known = 0;
                    for (int k = 0; k < nstarts; k++)
                        if (starts[k] == fn) known = 1;
                    if (!known && nstarts < 8) starts[nstarts++] = fn;
                }
            }
        }
        for (int k = 0; k < nstarts; k++) {
            if (!dxgi_function_matches(parts, count, bytes, starts[k])) continue;
            targets++;
            DWORD off;
            if (!pe_rva_to_off(parts, count, starts[k], &off) ||
                off + sizeof(dxgi_ok_stub) > size || !memcmp(bytes + off, dxgi_ok_stub, sizeof(dxgi_ok_stub)))
                continue;
            memcpy(bytes + off, dxgi_ok_stub, sizeof(dxgi_ok_stub));
            patched++;
        }
        if (patched) {
            SetFilePointer(file, 0, NULL, FILE_BEGIN);
            DWORD put = 0;
            while (put < size) {
                DWORD chunk = 0;
                if (!WriteFile(file, bytes + put, size - put, &chunk, NULL) || !chunk) break;
                put += chunk;
            }
            FlushFileBuffers(file);
        }
    }
    free(bytes);
    CloseHandle(file);
    if (targets && !patched) log_wide("launch: dxgi already answers D3D11: ", path);
    if (patched) {
        log_wide("launch: dxgi patched for the D3D11 adapter check: ", path);
        char line[96];
        snprintf(line, sizeof(line), "launch: dxgi CheckInterfaceSupport rewritten in %d function(s)", patched);
        log_bridge(line);
    }
    return patched;
}

static void strip_nt_prefix(WCHAR *path) {
    if (!wcsncmp(path, L"\\??\\", 4)) memmove(path, path + 4, (wcslen(path + 4) + 1) * sizeof(WCHAR));
}

/* The builtin loader path and the prefix's system32 copy can differ; both are the same code, so both are patched. */
static void patch_builtin_dxgi(void) {
    WCHAR (*candidates)[PATH_CHARS] = malloc(8 * sizeof(*candidates));
    if (!candidates) return;
    int count = 0;
    WCHAR dir[PATH_CHARS], path[PATH_CHARS];
    char value[2048];
    if (GetEnvironmentVariableA("WINEDLLDIR0", value, sizeof(value))) {
        if (wide_from_path(value, dir) && join_path(path, PATH_CHARS, dir, L"aarch64-windows\\dxgi.dll"))
            copy_text(candidates[count++], PATH_CHARS, path);
    }
    WCHAR sys[PATH_CHARS];
    if (system_dir(sys) && join_path(path, PATH_CHARS, sys, L"dxgi.dll") && count < 8)
        copy_text(candidates[count++], PATH_CHARS, path);
    if (GetEnvironmentVariableA("WINEPREFIX", value, sizeof(value))) {
        if (wide_from_path(value, dir) && join_path(path, PATH_CHARS, dir, L"drive_c\\windows\\system32\\dxgi.dll") &&
            count < 8)
            copy_text(candidates[count++], PATH_CHARS, path);
    }
    if (GetEnvironmentVariableA("STEAM_COMPAT_TOOL_PATHS", value, sizeof(value))) {
        for (char *part = value; part && *part;) {
            char *end = strchr(part, ':');
            if (!end) end = strchr(part, ';');
            size_t len = end ? (size_t)(end - part) : strlen(part);
            if (len && len < 900 && count < 8) {
                char base[1024], android[PATH_CHARS + 256];
                snprintf(base, sizeof(base), "%.*s", (int)len, part);
                guest_path_to_android(base, android, sizeof(android));
                if (wide_from_path(android, dir) &&
                    join_path(path, PATH_CHARS, dir, L"files\\lib\\wine\\aarch64-windows\\dxgi.dll"))
                    copy_text(candidates[count++], PATH_CHARS, path);
            }
            part = end ? end + 1 : NULL;
        }
    }
    for (int i = 0; i < count; i++) {
        copy_text(path, PATH_CHARS, candidates[i]);
        strip_nt_prefix(path);
        int duplicate = 0;
        for (int k = 0; k < i; k++) {
            copy_text(dir, PATH_CHARS, candidates[k]);
            strip_nt_prefix(dir);
            if (!wcscmp(dir, path)) duplicate = 1;
        }
        if (duplicate || !file_exists(path)) continue;
        patch_dxgi_file(path);
    }
    free(candidates);
}

/* Wine's ARM64 builtins were not found in this Proton (LoadLibrary(dxgi.dll) turned into ERROR_MOD_NOT_FOUND
 * after the x86-64 file was retired), so record where the loader looks and what those directories hold. */
static void log_env(const char *name) {
    char value[1024];
    DWORD size = GetEnvironmentVariableA(name, value, sizeof(value));
    char line[1200];
    if (!size) snprintf(line, sizeof(line), "launch: %s is not set", name);
    else snprintf(line, sizeof(line), "launch: %s=%s", name, value);
    log_bridge(line);
}

static void probe_dll_dir(const WCHAR *dir) {
    static const WCHAR *const names[] = {L"dxgi.dll", L"d3d11.dll"};
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        WCHAR path[PATH_CHARS];
        wcsncpy(path, dir, PATH_CHARS - 1);
        path[PATH_CHARS - 1] = 0;
        size_t len = wcslen(path);
        if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
        wcsncat(path, names[i], PATH_CHARS - 1 - wcslen(path));
        WORD machine = 0;
        if (!pe_machine_of(path, &machine)) continue;
        if (machine == 0xaa64 || machine == 0xa64e) log_wide("launch: ARM64 3D dll found at ", path);
        else log_wide("launch: non-ARM64 3D dll found at ", path);
    }
}

static int dll_pair_arm64(const WCHAR *dir) {
    static const WCHAR *const names[] = {L"dxgi.dll", L"d3d11.dll"};
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        WCHAR path[PATH_CHARS];
        wcsncpy(path, dir, PATH_CHARS - 1);
        path[PATH_CHARS - 1] = 0;
        size_t len = wcslen(path);
        if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
        wcsncat(path, names[i], PATH_CHARS - 1 - wcslen(path));
        WORD machine = 0;
        if (!pe_machine_of(path, &machine)) return 0;
        if (machine != 0xaa64 && machine != 0xa64e) return 0;
    }
    return 1;
}

static void prepend_dll_path(const char *dir) {
    char old[4096];
    DWORD size = GetEnvironmentVariableA("WINEDLLPATH", old, sizeof(old));
    if (size && strstr(old, dir)) return;
    char combined[8192];
    if (size) snprintf(combined, sizeof(combined), "%s:%s", dir, old);
    else snprintf(combined, sizeof(combined), "%s", dir);
    if (SetEnvironmentVariableA("WINEDLLPATH", combined)) {
        char line[1300];
        snprintf(line, sizeof(line), "launch: WINEDLLPATH gains %s", dir);
        log_bridge(line);
    }
}

/* Wine's compiled-in builtin paths do not always reach a Proton tool unpacked into the app, which is why the
 * builtin dxgi/d3d11 could not be found after the x86-64 DXVK files were retired. WINEDLLPATH is searched with the
 * architecture directory appended; the tool's ARM64 DXVK goes in front so `n,b` resolves the real D3D11 that the
 * client needs, and the tool's Wine builtins stay behind it as the fallback. */
static void fix_dll_path(void) {
    static const char *const vars[] = {"STEAM_COMPAT_TOOL_PATHS", "PROTONPATH", "WINEDLLPATH"};
    for (size_t v = 0; v < sizeof(vars) / sizeof(vars[0]); v++) {
        char value[2048];
        if (!GetEnvironmentVariableA(vars[v], value, sizeof(value))) continue;
        for (char *part = value; part && *part;) {
            char *end = strchr(part, ':');
            if (!end) end = strchr(part, ';');
            size_t len = end ? (size_t)(end - part) : strlen(part);
            if (len && len < 900) {
                char entry[1024], base[PATH_CHARS + 256], wine[1300], dll_dir[1400], builtin[1500], dxvk_dir[1560], dxvk[1600];
                snprintf(entry, sizeof(entry), "%.*s", (int)len, part);
                guest_path_to_android(entry, base, sizeof(base));
                snprintf(wine, sizeof(wine), "%s/files/lib/wine", base);
                snprintf(dll_dir, sizeof(dll_dir), "%s/aarch64-windows", base);
                snprintf(builtin, sizeof(builtin), "%s/aarch64-windows", wine);
                /* WINEDLLPATH holds the directory *above* the architecture dir (Wine appends aarch64-windows). */
                snprintf(dxvk_dir, sizeof(dxvk_dir), "%s/dxvk", wine);
                snprintf(dxvk, sizeof(dxvk), "%s/aarch64-windows", dxvk_dir);
                /* DXVK must win the n,b override: the prefix's system32 links point at it, and the client rejects
                   Wine's wined3d D3D11. Prepend the fallbacks first so DXVK ends up in front of them. */
                const char *checks[] = {dll_dir, builtin, dxvk};
                const char *adds[] = {base, wine, dxvk_dir};
                for (size_t b = 0; b < 3; b++) {
                    WCHAR wide[PATH_CHARS];
                    if (!wide_from_path(checks[b], wide)) continue;
                    if (dll_pair_arm64(wide)) prepend_dll_path(adds[b]);
                }
            }
            part = end ? end + 1 : NULL;
        }
    }
    log_env("WINEDLLPATH");
}

/* The Proton's aarch64 DXVK is ARM64EC; a pure ARM64 game rejects it. The helper carries its own pure-ARM64
 * DXVK and writes it into the prefix's system32, so the client loads a real D3D11 implementation. */
static void install_bundled_dxvk(void) {
    char prefix[PATH_CHARS];
    if (!GetEnvironmentVariableA("WINEPREFIX", prefix, sizeof(prefix))) {
        log_bridge("launch: bundled DXVK skipped: WINEPREFIX is not set");
        return;
    }
    char sys_a[PATH_CHARS + 64];
    snprintf(sys_a, sizeof(sys_a), "%s/drive_c/windows/system32", prefix);
    WCHAR sys[PATH_CHARS];
    if (!wide_from_path(sys_a, sys)) return;
    struct { const WCHAR *name; const unsigned char *data; const unsigned char *end; } files[] = {
        {L"dxgi.dll", dxgi_dll_image, dxgi_dll_image_end},
        {L"d3d11.dll", d3d11_dll_image, d3d11_dll_image_end},
    };
    for (size_t i = 0; i < sizeof(files) / sizeof(files[0]); i++) {
        WCHAR dst[PATH_CHARS];
        if (!join_path(dst, PATH_CHARS, sys, files[i].name)) continue;
        LONGLONG want = (LONGLONG)(files[i].end - files[i].data);
        LARGE_INTEGER have = {0};
        HANDLE f = CreateFileW(dst, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                               NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
        if (f != INVALID_HANDLE_VALUE) {
            GetFileSizeEx(f, &have);
            CloseHandle(f);
        }
        if (have.QuadPart == want) {
            log_wide("launch: embedded ARM64 DXVK already in system32: ", dst);
            continue;
        }
        DeleteFileW(dst);
        f = CreateFileW(dst, GENERIC_WRITE, 0, NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
        if (f == INVALID_HANDLE_VALUE) {
            char line[PATH_CHARS + 96];
            snprintf(line, sizeof(line), "launch: cannot write bundled DXVK (%lu)", (unsigned long)GetLastError());
            log_bridge(line);
            continue;
        }
        DWORD wrote = 0;
        BOOL ok = WriteFile(f, files[i].data, (DWORD)want, &wrote, NULL) && wrote == (DWORD)want;
        CloseHandle(f);
        if (ok) {
            log_wide("launch: embedded ARM64 DXVK installed in system32: ", dst);
        } else {
            char line[PATH_CHARS + 96];
            snprintf(line, sizeof(line), "launch: bundled DXVK write failed (%lu)", (unsigned long)GetLastError());
            log_bridge(line);
        }
    }
}

static void probe_builtins(void) {
    static const char *const vars[] = {"WINEDLLPATH", "WINEDLLDIR0", "STEAM_COMPAT_TOOL_PATHS", "PROTONPATH", "WINEPREFIX"};
    for (size_t v = 0; v < sizeof(vars) / sizeof(vars[0]); v++) {
        log_env(vars[v]);
        char value[1024];
        if (!GetEnvironmentVariableA(vars[v], value, sizeof(value))) continue;
        for (char *part = value; part && *part;) {
            char *end = strchr(part, ':');
            if (!end) end = strchr(part, ';');
            size_t len = end ? (size_t)(end - part) : strlen(part);
            if (len && len < 900) {
                char entry[1024];
                memcpy(entry, part, len);
                entry[len] = 0;
                WCHAR wide[PATH_CHARS];
                if (wide_from_path(entry, wide)) {
                    probe_dll_dir(wide);
                    static const WCHAR *const subdirs[] = {L"aarch64-windows", L"files\\lib\\wine\\aarch64-windows"};
                    for (size_t s = 0; s < sizeof(subdirs) / sizeof(subdirs[0]); s++) {
                        WCHAR sub[PATH_CHARS];
                        wcsncpy(sub, wide, PATH_CHARS - 1);
                        sub[PATH_CHARS - 1] = 0;
                        if (sub[wcslen(sub) - 1] != L'\\') wcsncat(sub, L"\\", PATH_CHARS - 1 - wcslen(sub));
                        wcsncat(sub, subdirs[s], PATH_CHARS - 1 - wcslen(sub));
                        probe_dll_dir(sub);
                    }
                }
            }
            part = end ? end + 1 : NULL;
        }
    }
}


/* The client refuses the adapter with dx11:false and its own log stops there. Run a minimal D3D11 program in the same
 * prefix and environment so its HRESULTs land in wow-d3d.txt next to this helper. */
static void run_d3d_probe(const WCHAR *directory) {
    WCHAR exe[PATH_CHARS], out[PATH_CHARS], command[PATH_CHARS];
    wcsncpy(exe, directory, PATH_CHARS - 1);
    exe[PATH_CHARS - 1] = 0;
    size_t len = wcslen(exe);
    if (len && exe[len - 1] != L'\\') wcsncat(exe, L"\\", PATH_CHARS - 1 - len);
    wcsncat(exe, L"wow-d3dprobe.exe", PATH_CHARS - 1 - wcslen(exe));
    wcsncpy(out, directory, PATH_CHARS - 1);
    out[PATH_CHARS - 1] = 0;
    len = wcslen(out);
    if (len && out[len - 1] != L'\\') wcsncat(out, L"\\", PATH_CHARS - 1 - len);
    wcsncat(out, L"wow-d3dprobe.txt", PATH_CHARS - 1 - wcslen(out));
    HANDLE file = CreateFileW(exe, GENERIC_WRITE, 0, NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) {
        log_bridge("launch: cannot write the D3D probe");
        return;
    }
    DWORD written = 0;
    BOOL ok = WriteFile(file, wow_d3dprobe_exe, wow_d3dprobe_exe_len, &written, NULL) &&
              written == wow_d3dprobe_exe_len;
    CloseHandle(file);
    if (!ok) {
        log_bridge("launch: cannot write the D3D probe");
        return;
    }
    SECURITY_ATTRIBUTES inheritable = {sizeof(inheritable), NULL, TRUE};
    HANDLE log = CreateFileW(out, GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &inheritable, CREATE_ALWAYS,
                             FILE_ATTRIBUTE_NORMAL, NULL);
    STARTUPINFOW startup = {.cb = sizeof(startup)};
    if (log != INVALID_HANDLE_VALUE) {
        startup.dwFlags = STARTF_USESTDHANDLES;
        startup.hStdOutput = log;
        startup.hStdError = log;
    }
    PROCESS_INFORMATION child;
    memset(&child, 0, sizeof(child));
    wcsncpy(command, L"wow-d3dprobe.exe", PATH_CHARS - 1);
    command[PATH_CHARS - 1] = 0;
    /* The probe's stderr is this file, so Wine's own dxgi warnings explain a failed swapchain. */
    SetEnvironmentVariableW(L"WINEDEBUG", L"err+all,+dxgi,+d3d11");
    if (CreateProcessW(exe, command, NULL, NULL, log != INVALID_HANDLE_VALUE, CREATE_NO_WINDOW, NULL, directory,
                       &startup, &child)) {
        DWORD wait = WaitForSingleObject(child.hProcess, 20000);
        log_bridge(wait == WAIT_OBJECT_0 ? "launch: D3D probe finished; see wow-d3dprobe.txt"
                                         : "launch: D3D probe timed out");
        CloseHandle(child.hThread);
        CloseHandle(child.hProcess);
    } else {
        log_bridge("launch: the D3D probe did not start");
    }
    if (log != INVALID_HANDLE_VALUE) CloseHandle(log);
}

/* Writes the child's environment to wow-env.txt, so a value the helper sets from a PE parent can be checked. */
static void dump_child_env(const WCHAR *directory) {
    WCHAR path[PATH_CHARS];
    wcsncpy(path, directory, PATH_CHARS - 1);
    path[PATH_CHARS - 1] = 0;
    size_t len = wcslen(path);
    if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
    wcsncat(path, L"wow-env.txt", PATH_CHARS - 1 - wcslen(path));
    WCHAR command[PATH_CHARS];
    wcsncpy(command, L"cmd.exe /c (set & echo STDERR_TEST 1>&2) > \"", PATH_CHARS - 1);
    command[PATH_CHARS - 1] = 0;
    wcsncat(command, path, PATH_CHARS - 1 - wcslen(command));
    wcsncat(command, L"\" 2>&1", PATH_CHARS - 1 - wcslen(command));
    STARTUPINFOW startup = {.cb = sizeof(startup)};
    PROCESS_INFORMATION child;
    memset(&child, 0, sizeof(child));
    if (CreateProcessW(NULL, command, NULL, NULL, FALSE, CREATE_NO_WINDOW, NULL, directory, &startup, &child)) {
        WaitForSingleObject(child.hProcess, 10000);
        CloseHandle(child.hThread);
        CloseHandle(child.hProcess);
    }
}

/* Resolve the names the way the client will, so the exact file that fails to load is the one handled. */
static int retire_broken_dxvk(const WCHAR *directory) {
    static const WCHAR *const names[] = {L"dxgi.dll", L"d3d11.dll"};
    static const char *const labels[] = {"dxgi.dll", "d3d11.dll"};
    int retired = 0;
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        WCHAR found[PATH_CHARS];
        DWORD size = SearchPathW(NULL, names[i], NULL, PATH_CHARS, found, NULL);
        if (size && size < PATH_CHARS) {
            log_wide("launch: resolves to ", found);
            char where[PATH_CHARS];
            if (WideCharToMultiByte(CP_UTF8, 0, found, -1, where, sizeof(where), NULL, NULL) > 0)
                retired += retire_if_wrong_arch(found, where, labels[i]);
        } else {
            char line[96];
            snprintf(line, sizeof(line), "launch: %s not on the search path", labels[i]);
            log_bridge(line);
        }
    }
    WCHAR dir[PATH_CHARS];
    if (system_dir(dir)) {
        for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
            WCHAR path[PATH_CHARS];
            wcsncpy(path, dir, PATH_CHARS - 1);
            path[PATH_CHARS - 1] = 0;
            size_t len = wcslen(path);
            if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
            wcsncat(path, names[i], PATH_CHARS - 1 - wcslen(path));
            retired += retire_if_wrong_arch(path, "the system folder", labels[i]);
        }
    }
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        WCHAR path[PATH_CHARS];
        wcsncpy(path, directory, PATH_CHARS - 1);
        path[PATH_CHARS - 1] = 0;
        size_t len = wcslen(path);
        if (len && path[len - 1] != L'\\') wcsncat(path, L"\\", PATH_CHARS - 1 - len);
        wcsncat(path, names[i], PATH_CHARS - 1 - wcslen(path));
        retired += retire_if_wrong_arch(path, "the game folder", labels[i]);
    }
    return retired;
}

/* Wine's CreateProcessW does not strip quotes from the first token, and the game's loader fails on a quoted path:
 * pass the executable as lpApplicationName and keep the first command-line token bare (short path when needed).
 *
 * Android storage has no 8.3 aliases, so Wine's GetShortPathNameW keeps the long name and a folder like
 * "Warcraft III" would never start. Then the helper starts in the executable's folder and hands over just its file
 * name, which has no space; lpApplicationName still carries the full path (that parameter is not parsed).
 *
 * The game's own stdout/stderr is where DXVK and Wine report a failed D3D device ("unable to start 3D
 * acceleration" on screen, the reason only in the log), and a detached child has nowhere to write it. Append it to
 * wow-game.log next to this helper and point DXVK's log at the game folder as well. */
static int launch_game(const WCHAR *exe, const WCHAR *directory, const WCHAR *const *args, int arg_count,
                       PROCESS_INFORMATION *child) {
    WCHAR command[BRIDGE_COMMAND_LIMIT];
    WCHAR short_path[PATH_CHARS];
    WCHAR exe_dir[PATH_CHARS];
    const WCHAR *first = exe;
    const WCHAR *app_name = exe;
    command[0] = 0;
    if (has_space(exe)) {
        DWORD size = GetShortPathNameW(exe, short_path, PATH_CHARS);
        if (size && size < PATH_CHARS && !has_space(short_path)) {
            first = short_path;
        } else {
            const WCHAR *base = wcsrchr(exe, L'\\');
            base = base ? base + 1 : exe;
            if (!copy_text(exe_dir, PATH_CHARS, exe) || !parent_of(exe_dir) || has_space(base)) {
                log_bridge("launch: the game path has a space and no short name");
                return 0;
            }
            if (!SetCurrentDirectoryW(exe_dir)) {
                log_bridge("launch: could not enter the game folder");
                return 0;
            }
            first = base;
            app_name = base;
            log_bridge("launch: no short name; starting from the game folder by file name");
        }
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
            /* DroidDeck's own default for this option; wined3d's Vulkan renderer can expose a device the client
               accepts, while GL through Zink reported dx11:false. */
            SetEnvironmentVariableW(L"WINE_D3D_CONFIG", L"renderer=vulkan");
        }
    }
    /* Force Wine's own d3d11/dxgi only when the Proton's DXVK cannot load in this ARM64 client. Wine applies the
       last override for a name, so appending to the Proton's list makes ours win. */
    static const WCHAR builtin_3d[] = L"d3d11=b;dxgi=b";
    WCHAR overrides[4096];
    DWORD overrides_len = GetEnvironmentVariableW(L"WINEDLLOVERRIDES", overrides,
                                                  (DWORD)(sizeof(overrides) / sizeof(overrides[0])));
    size_t overrides_cap = sizeof(overrides) / sizeof(overrides[0]);
    retire_broken_dxvk(directory);
    WORD exe_machine = 0;
    if (pe_machine_of(exe, &exe_machine)) {
        char line[96];
        snprintf(line, sizeof(line), "launch: game exe machine=0x%04x", exe_machine);
        log_bridge(line);
    }
    probe_builtins();
    patch_builtin_dxgi();
    install_bundled_dxvk();
    /* Only when no usable ARM64 DXVK landed in system32 does WINEDLLPATH need to point at Wine's builtins; while
       DXVK is there, leaving it unset keeps the native override resolving to system32. */
    if (dxvk_unusable_in_arm64()) fix_dll_path();
    if (!dxvk_unusable_in_arm64()) {
        /* A previous run forced builtin in the prefix registry after retiring a broken x86-64 DXVK; that outlives
           the environment's n,b and would keep Wine's wined3d D3D11 in use. Put the native order back. */
        int registry = reg_write_string(HKEY_CURRENT_USER, "Software\\Wine\\DllOverrides", "dxgi", "native,builtin") &&
                       reg_write_string(HKEY_CURRENT_USER, "Software\\Wine\\DllOverrides", "d3d11", "native,builtin");
        log_bridge(registry ? "launch: the Proton's ARM64 DXVK is kept (prefix DllOverrides native,builtin)"
                            : "launch: the Proton's ARM64 DXVK is kept");
    } else {
        /* Third layer: env vars from a PE parent were not picked up on the device, but Wine reads DllOverrides
           from this key for every process in the prefix. */
        int registry = reg_write_string(HKEY_CURRENT_USER, "Software\\Wine\\DllOverrides", "dxgi", "builtin") &&
                       reg_write_string(HKEY_CURRENT_USER, "Software\\Wine\\DllOverrides", "d3d11", "builtin");
        log_bridge(registry ? "launch: prefix DllOverrides keep dxgi/d3d11 builtin"
                            : "launch: could not write the prefix DllOverrides");
        if (overrides_len == 0) {
            SetEnvironmentVariableW(L"WINEDLLOVERRIDES", builtin_3d);
        } else if ((size_t)overrides_len + 1 + wcslen(builtin_3d) + 1 <= overrides_cap) {
            overrides[overrides_len] = L';';
            memcpy(overrides + overrides_len + 1, builtin_3d, (wcslen(builtin_3d) + 1) * sizeof(WCHAR));
            SetEnvironmentVariableW(L"WINEDLLOVERRIDES", overrides);
        } else {
            log_bridge("launch: WINEDLLOVERRIDES too long; Wine's d3d11/dxgi not forced");
        }
    }
    dump_child_env(directory);
    run_d3d_probe(directory);
    /* Diagnostic: the client's own D3D calls explain why it drops the adapter. */
    SetEnvironmentVariableW(L"WINEDEBUG", L"err+all,+dxgi,+d3d11");
    BOOL started = CreateProcessW(app_name, command, NULL, NULL, game_log != INVALID_HANDLE_VALUE, CREATE_NO_WINDOW,
                                  NULL, directory, &startup, child);
    if (game_log != INVALID_HANDLE_VALUE) CloseHandle(game_log);
    if (!started) {
        char line[128];
        int n = snprintf(line, sizeof(line), "launch: CreateProcessW failed (%lu)", (unsigned long)GetLastError());
        if (n > 0) log_bridge(line);
        return 0;
    }
    log_bridge("launch: started the game; its output goes to wow-game.log");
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

/* Returns 1 when the game was started and has exited, 0 when nothing was started (the caller may launch direct).
 * `session_ready` is set once the token belongs to this launch, even if starting the game then fails: the caller
 * can retry with the launcher-login arguments instead of dropping the token. */
static int handoff(const WCHAR *request_path, const WCHAR *game, const WCHAR *directory, const WCHAR *login_dir,
                   const WCHAR *const *args, int arg_count, int *session_ready) {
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

    if (session_ready) *session_ready = 0;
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
    if (session_ready) *session_ready = 1;
    log_bridge("session: token stored");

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
        /* A stored token the caller is about to retry with must survive this cleanup; it clears it after that
         * launch, so a token still cannot outlive the launch it was issued for. */
        int keep_for_retry = session_ready && *session_ready && !started;
        if (owns_token && !keep_for_retry) {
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
    return handoff(argv[1], argv[2], directory, directory, args, count, NULL) ? 0 : 2;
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
        int ready = 0;
        if (!no_login_file(flavor_dir)) {
            log_bridge("session: login.txt present; skipping the browser session");
        } else if (handoff(login_path, game_exe, flavor_dir, flavor_dir, session_args, 4, &ready)) {
            return 0;
        } else if (ready) {
            log_bridge("session: token stored; retrying with the launcher login");
            int launched = run_game(game_exe, flavor_dir, session_args, 4);
            /* The token was stored for this retry: clear it when that launch ends, success or not. */
            clear_session_token();
            return launched ? 0 : 2;
        } else {
            log_bridge("session: handoff unavailable; starting without one");
        }
    }
    const WCHAR *direct_args[] = {L"-d3d11"};
    log_bridge("direct launch");
    return run_game(game_exe, flavor_dir, direct_args, 1) ? 0 : 2;
}
