/* Prints what this Wine's D3D11 reports, so a failed client device creation can be compared against a minimal
 * device. d3d11 is loaded by name: the probe needs no import library and runs in the same prefix as the game. */
#include <stdio.h>
#include <windows.h>

typedef HRESULT(WINAPI *create_device_fn)(void *adapter, int driver_type, HMODULE software, UINT flags,
                                          const UINT *feature_levels, UINT feature_level_count, UINT sdk_version,
                                          void **device, UINT *feature_level, void **context);

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    HMODULE d3d11 = LoadLibraryW(L"d3d11.dll");
    printf("LoadLibrary(d3d11.dll)=%p last_error=%lu\n", (void *)d3d11, (unsigned long)GetLastError());
    if (!d3d11) return 0;
    create_device_fn create = (create_device_fn)(void *)GetProcAddress(d3d11, "D3D11CreateDevice");
    printf("D3D11CreateDevice=%p\n", (void *)create);
    static const UINT levels[] = {0xb100, 0xb000, 0xa100, 0xa000}; /* 11_1, 11_0, 10_1, 10_0 */
    for (size_t i = 0; i < sizeof(levels) / sizeof(levels[0]); i++) {
        void *device = NULL, *context = NULL;
        UINT level = 0;
        HRESULT hr = create ? create(NULL, 1 /*HARDWARE*/, NULL, 0, &levels[i], 1, 7 /*SDK_VERSION*/,
                                     &device, &level, &context)
                            : E_FAIL;
        printf("feature_level=0x%x hr=0x%08lx got=0x%x device=%p context=%p\n", levels[i], (unsigned long)hr,
               level, device, context);
    }
    return 0;
}
