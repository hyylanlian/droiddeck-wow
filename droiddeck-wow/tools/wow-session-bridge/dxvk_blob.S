/* Pure ARM64 DXVK 3.1.1 (MSYS2 clangarm64, coff-arm64). The Proton's own aarch64-windows DXVK is
 * ARM64EC, which a pure ARM64 game cannot load, so the helper carries these and writes them into the
 * prefix's system32 before the game starts. Kept in one read-only section; byte-for-byte reproducible. */
    .section .rdata,"dr"

    .globl dxgi_dll_image
dxgi_dll_image:
    .incbin "dxvk/dxgi.dll"
    .globl dxgi_dll_image_end
dxgi_dll_image_end:

    .globl d3d11_dll_image
d3d11_dll_image:
    .incbin "dxvk/d3d11.dll"
    .globl d3d11_dll_image_end
d3d11_dll_image_end:
