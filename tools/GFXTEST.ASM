; GFXTEST.COM: graphics mode 13h, palette, a drawn block, the mouse driver (INT 33h) and an
; INT 16h keystroke store. Prints the results in text mode when done.
; Build: nasm -f bin -o GFXTEST.COM GFXTEST.ASM
        org 100h
start:
        mov ax, 0012h              ; mode 12h is not provided: it must be refused
        int 10h
        mov ax, 0013h              ; mode 13h: 320x200, 256 colours
        int 10h

        mov dx, 3C8h               ; palette entry 5 = red
        mov al, 5
        out dx, al
        mov dx, 3C9h
        mov al, 63
        out dx, al
        mov al, 0
        out dx, al
        out dx, al

        mov ax, 0A000h             ; a 10x10 block of colour 5 at (10,10)
        mov es, ax
        mov di, 10*320+10
        mov cx, 10
.rows:  push cx
        mov cx, 10
        mov al, 5
        rep stosb
        add di, 310
        pop cx
        loop .rows

        mov ah, 0Fh                ; current mode
        int 10h
        mov [mode_seen], al

        xor ax, ax                 ; mouse driver reset
        int 33h
        cmp ax, 0FFFFh
        je .mouseok                ; 8086 code only: a long jne would need a 386 opcode
        jmp .nomouse
.mouseok:
        mov [buttons_n], bx
        mov ax, 1                  ; show the cursor
        int 33h

        mov ah, 0                  ; wait for the host's key (the mouse is set first)
        int 16h

        mov ax, 3                  ; position and buttons
        int 33h
        mov [btn], bx
        mov [xpos], cx
        mov [ypos], dx

        mov ax, 5                  ; left button presses since the last call
        xor bx, bx
        int 33h
        mov [presses], bx

        mov ch, 2Ch                ; store the keystroke 2C7Ah, then read it back
        mov cl, 7Ah
        mov ah, 05h
        int 16h
        mov ah, 0
        int 16h
        mov [stored], ax

        mov ax, 3                  ; back to text mode
        int 10h
        mov si, s_x
        call print
        mov ax, [xpos]
        call hex16
        mov si, s_y
        call print
        mov ax, [ypos]
        call hex16
        mov si, s_b
        call print
        mov ax, [btn]
        call hex16
        mov si, s_p
        call print
        mov ax, [presses]
        call hex16
        mov si, s_m
        call print
        mov al, [mode_seen]
        call hex8
        mov si, s_k
        call print
        mov ax, [stored]
        call hex16
        mov si, s_ok
        call print
        mov ax, 4C00h
        int 21h

.nomouse:
        mov ax, 3
        int 10h
        mov si, s_nomouse
        call print
        mov ax, 4C00h
        int 21h

hex16:  push ax
        mov al, ah
        call hex8
        pop ax
hex8:   push ax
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
        mov ah, 0Eh
        mov bx, 7
        int 10h
        ret

print:  lodsb
        or al, al
        jz .done
        mov ah, 0Eh
        mov bx, 7
        int 10h
        jmp print
.done:  ret

mode_seen: db 0
buttons_n: dw 0
btn:       dw 0
xpos:      dw 0
ypos:      dw 0
presses:   dw 0
stored:    dw 0
s_x:  db 'X=', 0
s_y:  db ' Y=', 0
s_b:  db ' B=', 0
s_p:  db ' P=', 0
s_m:  db ' M=', 0
s_k:  db ' K=', 0
s_ok: db ' OK', 13, 10, 0
s_nomouse: db 'NO MOUSE', 13, 10, 0
