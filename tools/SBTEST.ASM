; SBTEST.COM: exercises the Sound Blaster 16 through the CPU.
;  - hooks IRQ 5 (INT 0Dh), unmasks it in the PIC
;  - resets the DSP, sets 11025 Hz, starts a single-cycle 8-bit DMA block on channel 1
;  - waits for its IRQ, then starts an auto-init block (128 samples), waits for 4 IRQs
;  - pauses the DMA and prints "SB OK"
; Build: nasm -f bin -o SBTEST.COM SBTEST.ASM
        org 100h
start:
        xor ax, ax
        mov es, ax
        cli
        mov word [es:0x34], irq_handler
        mov ax, cs
        mov [es:0x36], ax
        in al, 21h
        and al, 0DFh               ; unmask IRQ 5
        out 21h, al
        sti

        mov dx, 226h               ; DSP reset
        mov al, 1
        out dx, al
        mov al, 0
        out dx, al

        ; physical address of buf = CS*16 + buf, as a page and a 16-bit offset
        mov ax, cs
        mov dx, ax
        shr dx, 12
        shl ax, 4
        add ax, buf
        adc dx, 0
        mov [addr16], ax
        mov [page], dl

        ; DMA channel 1: mask, address, page, count, unmask
        mov al, 5
        out 0Ah, al
        out 0Ch, al
        mov al, [addr16]
        out 02h, al
        mov al, [addr16+1]
        out 02h, al
        mov al, [page]
        out 83h, al
        out 0Ch, al
        mov al, 0FFh
        out 03h, al
        mov al, 0
        out 03h, al
        mov al, 1
        out 0Ah, al

        ; sample rate: time constant 165 gives about 11 kHz
        mov dx, 22Ch
        mov al, 40h
        out dx, al
        mov al, 165
        out dx, al

        ; single-cycle 8-bit block of 256 bytes (length 255)
        mov al, 14h
        out dx, al
        mov al, 0FFh
        out dx, al
        mov al, 0
        out dx, al

wait1:  cmp byte [irqcount], 1
        jb wait1

        ; auto-init 8-bit, block size 128 samples (48h takes length 127)
        mov dx, 22Ch
        mov al, 48h
        out dx, al
        mov al, 7Fh
        out dx, al
        mov al, 0
        out dx, al
        mov al, 1Ch
        out dx, al

wait2:  cmp byte [irqcount], 4
        jb wait2

        mov dx, 22Ch               ; pause playback
        mov al, 0D0h
        out dx, al

        mov si, msg
        call print
        mov ah, 4Ch
        int 21h

irq_handler:
        push ax
        push dx
        mov dx, 22Eh
        in al, dx                  ; acknowledge the 8-bit IRQ
        inc byte [irqcount]
        mov al, 20h
        out 20h, al                ; end of interrupt
        pop dx
        pop ax
        iret

print:  lodsb
        or al, al
        jz .done
        mov ah, 0Eh
        mov bx, 7
        int 10h
        jmp print
.done:  ret

irqcount: db 0
addr16:   dw 0
page:     db 0
msg:      db 'SB OK', 13, 10, 0
buf:
%assign i 0
%rep 256
        db i
%assign i i+1
%endrep
