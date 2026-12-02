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

typedef struct {
    UINT Width, Height;
    struct { UINT Numerator, Denominator; } RefreshRate;
    UINT Format, ScanlineOrdering;
} dxgi_mode;

typedef struct { UINT Count, Quality; } dxgi_sample;

typedef struct {
    dxgi_mode BufferDesc;
    dxgi_sample SampleDesc;
    UINT BufferUsage;
    UINT BufferCount;
    HWND OutputWindow;
    BOOL Windowed;
    UINT SwapEffect;
    UINT Flags;
} swap_desc;

typedef HRESULT(WINAPI *create_swap_fn)(void *adapter, int driver_type, HMODULE software, UINT flags,
                                        const UINT *feature_levels, UINT feature_level_count, UINT sdk_version,
                                        const swap_desc *desc, void **swapchain, void **device, UINT *feature_level,
                                        void **context);
typedef HRESULT(WINAPI *factory_swap_fn)(void *factory, void *device, swap_desc *desc, void **swapchain);
typedef HRESULT(WINAPI *enum_outputs_fn)(void *adapter, UINT index, void **output);
typedef HRESULT(WINAPI *output_desc_fn)(void *output, void *desc);

typedef struct {
    WCHAR DeviceName[32];
    RECT DesktopCoordinates;
    BOOL AttachedToDesktop;
    UINT Rotation;
    HMONITOR Monitor;
} output_desc;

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

static void attempt_swap(create_swap_fn create, HWND window, const char *label, UINT flags, UINT format, UINT effect,
                         UINT count) {
    swap_desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.BufferDesc.Width = 64;
    desc.BufferDesc.Height = 64;
    desc.BufferDesc.RefreshRate.Numerator = 60;
    desc.BufferDesc.RefreshRate.Denominator = 1;
    desc.BufferDesc.Format = format;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = 0x20; /* DXGI_USAGE_RENDER_TARGET_OUTPUT */
    desc.BufferCount = count;
    desc.OutputWindow = window;
    desc.Windowed = TRUE;
    desc.SwapEffect = effect;
    void *swapchain = NULL, *device = NULL, *context = NULL;
    UINT got = 0, level = 0xb000;
    HRESULT hr = create ? create(NULL, 1 /*HARDWARE*/, NULL, flags, &level, 1, 7, &desc, &swapchain, &device, &got,
                                 &context)
                        : E_FAIL;
    printf("%s flags=0x%x fmt=%u effect=%u hr=0x%08lx got=0x%x swapchain=%p device=%p\n", label, flags, format,
           effect, (unsigned long)hr, got, swapchain, device);
}

static void attempt_factory_swap(create_device_fn create, factory_swap_fn factory_swap, void *factory, HWND window,
                                 const char *label, UINT format, UINT effect, UINT count) {
    void *device = NULL, *context = NULL;
    UINT got = 0, level = 0xb000;
    HRESULT hr = create ? create(NULL, 1 /*HARDWARE*/, NULL, 0, &level, 1, 7, &device, &got, &context) : E_FAIL;
    if (FAILED(hr) || !factory_swap) {
        printf("%s device hr=0x%08lx\n", label, (unsigned long)hr);
        return;
    }
    swap_desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.BufferDesc.Width = 64;
    desc.BufferDesc.Height = 64;
    desc.BufferDesc.RefreshRate.Numerator = 60;
    desc.BufferDesc.RefreshRate.Denominator = 1;
    desc.BufferDesc.Format = format;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = 0x20;
    desc.BufferCount = count;
    desc.OutputWindow = window;
    desc.Windowed = TRUE;
    desc.SwapEffect = effect;
    void *swapchain = NULL;
    hr = factory_swap(factory, device, &desc, &swapchain);
    printf("%s hr=0x%08lx swapchain=%p\n", label, (unsigned long)hr, swapchain);
}

static LRESULT CALLBACK probe_window_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
    return DefWindowProcW(window, message, wparam, lparam);
}

static HWND probe_window(void) {
    WNDCLASSW wc;
    memset(&wc, 0, sizeof(wc));
    wc.lpfnWndProc = probe_window_proc;
    wc.hInstance = GetModuleHandleW(NULL);
    wc.lpszClassName = L"WowD3DProbe";
    RegisterClassW(&wc);
    return CreateWindowExW(0, wc.lpszClassName, L"probe", WS_OVERLAPPEDWINDOW, 0, 0, 64, 64, NULL, NULL,
                           wc.hInstance, NULL);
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
    HWND window = probe_window();
    printf("probe window=%p err=%lu\n", (void *)window, window ? 0UL : (unsigned long)GetLastError());
    if (window)
        printf("MonitorFromWindow=%p\n", (void *)MonitorFromWindow(window, 1 /*MONITOR_DEFAULTTONEAREST*/));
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
        enum_outputs_fn enum_outputs = (enum_outputs_fn)slot(adapter, 7);
        void *output = NULL;
        hr = enum_outputs(adapter, 0, &output);
        printf("EnumOutputs(0) hr=0x%08lx output=%p\n", (unsigned long)hr, output);
        if (output) {
            output_desc out;
            memset(&out, 0, sizeof(out));
            output_desc_fn get_output_desc = (output_desc_fn)slot(output, 7);
            hr = get_output_desc(output, &out);
            printf("Output.GetDesc hr=0x%08lx monitor=%p rect=%ld,%ld,%ld,%ld attached=%d name=%ls\n",
                   (unsigned long)hr, (void *)out.Monitor, out.DesktopCoordinates.left, out.DesktopCoordinates.top,
                   out.DesktopCoordinates.right, out.DesktopCoordinates.bottom, out.AttachedToDesktop, out.DeviceName);
        }
    }
    attempt(create, NULL, "device(default adapter)", 0, 0xb000);
    attempt(create, adapter, "device(adapter0)", 0, 0xb000);
    attempt(create, NULL, "device(bgra)", 0x20, 0xb000);
    attempt(create, NULL, "device(debug)", 0x1, 0xb000);
    attempt(create, NULL, "device(single-threaded)", 0x2, 0xb000);
    attempt(create, NULL, "device(video-support)", 0x800, 0xb000);
    attempt(create, NULL, "device(11_1)", 0, 0xb100);
    create_swap_fn create_swap =
        d3d11 ? (create_swap_fn)(void *)GetProcAddress(d3d11, "D3D11CreateDeviceAndSwapChain") : NULL;
    factory_swap_fn factory_swap = factory ? (factory_swap_fn)slot(factory, 10) : NULL;
    attempt_swap(create_swap, window, "swapchain(discard,rgba)", 0, 28, 0, 2);
    attempt_swap(create_swap, window, "swapchain(discard,bgra)", 0, 87, 0, 2);
    attempt_swap(create_swap, window, "swapchain(flip-discard,bgra)", 0, 87, 4, 2);
    attempt_swap(create_swap, window, "swapchain(video,bgra)", 0x800, 87, 0, 2);
    attempt_factory_swap(create, factory_swap, factory, window, "factory swapchain(discard,rgba)", 28, 0, 2);
    return 0;
}
