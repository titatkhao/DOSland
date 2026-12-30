; MOUSE.COM: the mouse driver. A resident program that takes INT 33h and passes each call to
; the emulator through the private interrupt 7Fh (the emulator answers it with the mouse).
; Loaded from AUTOEXEC.BAT, as on a real PC.
; Build: nasm -f bin -o MOUSE.COM MOUSE.ASM
        org 100h
start:
        xor ax, ax
        mov es, ax
        mov word [es:0CCh], handler      ; INT 33h: this driver
        mov ax, cs
        mov [es:0CEh], ax
        mov si, msg
        call print
        mov dx, resident_end             ; stay resident up to the end of the driver
        mov ax, 3100h                    ; terminate and stay resident, 0 paragraphs of extra
        int 21h

handler:
        int 7Fh                          ; the emulator does the mouse function
        iret

print:  lodsb
        or al, al
        jz .done
        mov ah, 0Eh
        mov bx, 7
        int 10h
        jmp print
.done:  ret

msg:    db 'Mouse driver installed', 13, 10, 0
resident_end:
