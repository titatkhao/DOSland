; KEYTEST.COM: reads each key with INT 16h and prints "SS AA" (scan, ASCII) in hex.
; Build: nasm -f bin -o KEYTEST.COM KEYTEST.ASM
        org 100h
loop_:
        mov ah, 0
        int 16h                 ; AH = scan code, AL = ASCII
        push ax
        mov al, ah
        call hex
        mov al, ' '
        call putc
        pop ax
        call hex
        mov al, 13
        call putc
        mov al, 10
        call putc
        jmp loop_

hex:    push ax
        shr al, 4
        call nib
        pop ax
        call nib
        ret

nib:    and al, 0Fh
        cmp al, 10
        jb .digit
        add al, 7
.digit: add al, '0'
putc:   mov ah, 0Eh
        mov bx, 7
        int 10h
        ret
