/* Prints what this Wine's DXGI/D3D11 report, so a failed client device creation can be compared against the same
 * checks done by hand. d3d11 and dxgi are loaded by name: no import library, and the probe runs in the game's own
 * prefix. */
#include <stdio.h>
#include <windows.h>

typedef HRESULT(WINAPI *create_device_fn)(void *adapter, int driver_type, HMODULE software, UINT flags,
                                          const UINT *feature_levels, UINT feature_level_count, UINT sdk_version,
                                          void **device, UINT *feature_level, void **context);
typedef HRESULT(WINAPI *create_factory_fn)(const GUID *iid, void **factory);
typedef HRESULT(WINAPI *enum_adapters_fn)(void *factory, UINT index, void **adapter);
typedef HRESULT(WINAPI *get_desc_fn)(void *adapter, void *desc);
typedef HRESULT(WINAPI *check_support_fn)(void *adapter, const GUID *iid, LONGLONG *umd);

typedef struct {
    WCHAR Description[128];
    UINT VendorId, DeviceId, SubSysId, Revision;
    SIZE_T DedicatedVideoMemory, DedicatedSystemMemory, SharedSystemMemory;
    LUID AdapterLuid;
} adapter_desc;

static const GUID iid_factory1 = {0x770aae78, 0xf26f, 0x4dba, {0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87}};
static const GUID iid_d3d11 = {0xdb6f6ddb, 0xac77, 0x4e88, {0x82, 0x53, 0x81, 0x9d, 0xf9, 0xbb, 0xf1, 0x40}};

static void *slot(void *object, int index) { return (*(void ***)object)[index]; }

static void attempt(create_device_fn create, void *adapter, const char *label, UINT flags, UINT level) {
    void *device = NULL, *context = NULL;
    UINT got = 0;
    HRESULT hr = create ? create(adapter, adapter ? 0 /*UNKNOWN*/ : 1 /*HARDWARE*/, NULL, flags, &level, 1, 7,
                                 &device, &got, &context)
                        : E_FAIL;
    printf("%s flags=0x%x fl=0x%x hr=0x%08lx got=0x%x device=%p\n", label, flags, level, (unsigned long)hr, got,
           device);
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    HMODULE d3d11 = LoadLibraryW(L"d3d11.dll");
    HMODULE dxgi = LoadLibraryW(L"dxgi.dll");
    printf("LoadLibrary d3d11=%p dxgi=%p\n", (void *)d3d11, (void *)dxgi);
    WCHAR module[1024];
    if (dxgi) {
        DWORD n = GetModuleFileNameW(dxgi, module, 1024);
        printf("dxgi module path=%ls (%lu)\n", n ? module : L"?", (unsigned long)n);
    }
    if (d3d11) {
        DWORD n = GetModuleFileNameW(d3d11, module, 1024);
        printf("d3d11 module path=%ls (%lu)\n", n ? module : L"?", (unsigned long)n);
    }
    create_device_fn create = d3d11 ? (create_device_fn)(void *)GetProcAddress(d3d11, "D3D11CreateDevice") : NULL;
    create_factory_fn factory_fn = dxgi ? (create_factory_fn)(void *)GetProcAddress(dxgi, "CreateDXGIFactory1") : NULL;
    void *factory = NULL;
    HRESULT hr = factory_fn ? factory_fn(&iid_factory1, &factory) : E_FAIL;
    printf("CreateDXGIFactory1 hr=0x%08lx factory=%p\n", (unsigned long)hr, factory);
    void *adapter = NULL;
    if (factory) {
        enum_adapters_fn enum1 = (enum_adapters_fn)slot(factory, 12);
        hr = enum1(factory, 0, &adapter);
        printf("EnumAdapters1(0) hr=0x%08lx adapter=%p\n", (unsigned long)hr, adapter);
    }
    if (adapter) {
        adapter_desc desc;
        memset(&desc, 0, sizeof(desc));
        get_desc_fn get_desc = (get_desc_fn)slot(adapter, 8);
        hr = get_desc(adapter, &desc);
        printf("GetDesc hr=0x%08lx vendor=0x%04x device=0x%04x desc=%ls\n", (unsigned long)hr, desc.VendorId,
               desc.DeviceId, desc.Description);
        check_support_fn check = (check_support_fn)slot(adapter, 9);
        LONGLONG umd = 0;
        hr = check(adapter, &iid_d3d11, &umd);
        printf("CheckInterfaceSupport(ID3D11Device) hr=0x%08lx umd=%lld\n", (unsigned long)hr, (long long)umd);
    }
    attempt(create, NULL, "device(default adapter)", 0, 0xb000);
    attempt(create, adapter, "device(adapter0)", 0, 0xb000);
    attempt(create, NULL, "device(bgra)", 0x20, 0xb000);
    attempt(create, NULL, "device(debug)", 0x1, 0xb000);
    attempt(create, NULL, "device(11_1)", 0, 0xb100);
    return 0;
}
