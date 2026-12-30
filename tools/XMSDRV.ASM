; XMSDRV.COM: makes the emulator's extended memory (XMS 2.0, 7 MB above the 1 MB line) visible.
; DOS programs and MEM find XMS through INT 2Fh. The boot code replaces the vectors from 20h to
; 3Fh with its own defaults, so the emulator cannot answer INT 2Fh itself. This driver takes the
; vector back, answers the two XMS requests (installation check AX=4300h and entry point AX=4310h),
; and passes every other INT 2Fh call to the program that had it before.
; The entry point is the emulator's ROM stub for vector E0h (see Xms.java).
; Loaded from AUTOEXEC.BAT, as on a real PC.
; Build: nasm -f bin -o XMSDRV.COM XMSDRV.ASM
        org 100h

MUX_INT         equ 2Fh
XMS_ENTRY_SEG   equ 0F000h
XMS_ENTRY_OFF   equ 0100h + 0E0h*4          ; 0480h, the stub for vector E0h

start:
        jmp install

handler:
        cmp ax, 4300h               ; XMS installation check
        je .installed
        cmp ax, 4310h               ; XMS entry point: ES:BX
        je .entry
        jmp far [cs:old_mux]        ; anything else: the previous handler
.installed:
        mov al, 80h                 ; installed
        iret
.entry:
        push ax
        mov ax, XMS_ENTRY_SEG
        mov es, ax
        mov bx, XMS_ENTRY_OFF
        pop ax
        iret

old_mux:        dw 0, 0
msg:            db 'DOSland extended memory (XMS 2.0, 7168 KB) installed', 13, 10, '$'

resident_end:

install:
        xor ax, ax
        mov es, ax
        mov ax, [es:MUX_INT*4]      ; keep the previous handler
        mov [old_mux], ax
        mov ax, [es:MUX_INT*4+2]
        mov [old_mux+2], ax
        mov word [es:MUX_INT*4], handler
        mov ax, cs
        mov [es:MUX_INT*4+2], ax
        mov dx, msg
        mov ah, 9
        int 21h
        mov dx, resident_end        ; bytes to keep, from the start of the PSP...
        add dx, 15
        shr dx, 4                   ; ...rounded up to paragraphs
        mov ax, 3100h
        int 21h
