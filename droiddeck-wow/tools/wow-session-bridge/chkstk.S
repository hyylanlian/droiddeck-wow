// Windows ARM64 stack probe. The compiler emits `mov x15, #(bytes / 16); bl __chkstk` before a frame
// larger than one page and adjusts SP itself afterwards, so this only touches one byte per page between
// the new frame and the current stack pointer. llvm-mingw normally supplies it from compiler-rt; it is
// defined here so the helper also links with a sysroot-only toolchain.
    .text
    .globl __chkstk
    .p2align 2
__chkstk:
    mov     x16, sp
    sub     x17, x16, x15, lsl #4
    and     x17, x17, #-4096
1:
    cmp     x17, x16
    b.hs    2f
    ldr     xzr, [x17]
    add     x17, x17, #0x1000
    b       1b
2:
    ret
