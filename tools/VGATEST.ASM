; VGATEST.COM: the VGA calls a graphics program makes before it draws.
;   1. Detect VGA: INT 10h AX=1A00h must answer AL=1Ah (a colour VGA display).
;   2. Detect EGA/VGA: INT 10h AX=1200h BL=10h must not answer BL=10h (no EGA means that).
;   3. Set mode 13h with the keep-memory bit (AL=93h), and confirm it with AH=0Fh.
;   4. Palette: set one register (AX=1010h) and read it back (AX=1015h).
;   5. Palette block: set two registers (AX=1012h), read them back (AX=1017h), compare.
;   6. Draw a pixel at A000:0 and go back to text mode.
; Prints VGA OK, or VGA FAIL at step N. The emulator is checked for the pixel and palette values.
; Build: nasm -f bin -o VGATEST.COM VGATEST.ASM
        org 100h

start:
        mov ax, 1A00h               ; 1: display combination code
        int 10h
        cmp al, 1Ah
        jne .f1
        mov ax, 1200h               ; 2: EGA/VGA information
        mov bl, 10h
        int 10h
        cmp bl, 10h
        je .f2
        mov ax, 0093h               ; 3: mode 13h, keep the screen memory
        int 10h
        mov ah, 0Fh
        int 10h
        cmp al, 13h
        jne .f3
        mov ax, 1010h               ; 4: one palette register: index 5 = (10, 20, 30)
        mov bx, 5
        mov dh, 10
        mov ch, 20
        mov cl, 30
        int 10h
        mov ax, 1015h
        mov bx, 5
        int 10h
        cmp dh, 10
        jne .f4
        cmp ch, 20
        jne .f4
        cmp cl, 30
        jne .f4
        push cs                     ; 5: a block of two registers, from our table
        pop es
        mov ax, 1012h
        mov bx, 7
        mov cx, 2
        mov dx, table
        int 10h
        mov ax, 1017h
        mov bx, 7
        mov cx, 2
        mov dx, readback
        int 10h
        mov si, table
        mov di, readback
        mov cx, 6
        cld
        repe cmpsb
        jne .f5
        mov ax, 0A000h              ; 6: a pixel in the framebuffer
        mov es, ax
        mov byte [es:0], 5
        mov ax, 0003h               ; back to text, the framebuffer is kept
        int 10h
        mov dx, msg_ok
        jmp show
.f1:    mov byte [digit], '1'
        jmp fail
.f2:    mov byte [digit], '2'
        jmp fail
.f3:    mov byte [digit], '3'
        jmp fail
.f4:    mov byte [digit], '4'
        jmp fail
.f5:    mov byte [digit], '5'
fail:   mov dx, msg_fail
show:   mov ah, 9
        int 21h
        mov ax, 4C00h
        int 21h

msg_ok:     db 'VGA OK', 13, 10, '$'
msg_fail:   db 'VGA FAIL at step '
digit:      db '0', 13, 10, '$'
table:      db 10, 11, 12, 13, 14, 15
readback:   times 6 db 0
