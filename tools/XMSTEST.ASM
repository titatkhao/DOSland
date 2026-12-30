; XMSTEST.COM: checks extended memory the way a DOS program does.
;   1. INT 2Fh AX=4300h: the XMS driver is installed (AL=80h).
;   2. INT 2Fh AX=4310h: the entry point, ES:BX.
;   3. XMS 08h: 7168 KB free (AX = largest block, DX = total).
;   4. XMS 09h: allocate 1024 KB, then XMS 0Ah frees it.
; Prints XMS OK, or XMS FAIL at step N.
; Build: nasm -f bin -o XMSTEST.COM XMSTEST.ASM
        org 100h

start:
        mov ax, 4300h
        int 2Fh
        cmp al, 80h
        jne .f1
        mov ax, 4310h
        int 2Fh
        mov [entry], bx
        mov [entry+2], es
        mov ah, 08h
        call far [entry]
        cmp ax, 7168
        jne .f2
        cmp dx, 7168
        jne .f2
        mov ah, 09h
        mov dx, 1024
        call far [entry]
        cmp ax, 1
        jne .f3
        mov [handle], dx
        mov ah, 0Ah
        mov dx, [handle]
        call far [entry]
        cmp ax, 1
        jne .f4
        mov dx, msg_ok
        jmp show
.f1:    mov byte [digit], '1'
        jmp fail
.f2:    mov byte [digit], '2'
        jmp fail
.f3:    mov byte [digit], '3'
        jmp fail
.f4:    mov byte [digit], '4'
fail:   mov dx, msg_fail
show:   mov ah, 9
        int 21h
        mov ax, 4C00h
        int 21h

entry:      dw 0, 0
handle:     dw 0
msg_ok:     db 'XMS OK', 13, 10, '$'
msg_fail:   db 'XMS FAIL at step '
digit:      db '0', 13, 10, '$'
