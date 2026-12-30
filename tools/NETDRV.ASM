; NETDRV.COM: the packet driver for DOSland's virtual network card.
;
; It offers the packet driver interface at INT 60h (the "PKT DRVR" signature is at offset 3, as
; the packet driver specification requires), and it receives frames from the card on IRQ 3
; through the card's private interrupt 7Eh (see NetCard.java for the card services).
;
; Interface summary:
;   AH=1  driver_info     -> BX=version, CH=1 (Ethernet class), CL=0, DX=0
;   AH=2  access_type     AL=1 (Ethernet), BX=type (0xFFFF or 0x0800 accepted), DL=0,
;                          ES:DI = receiver. Returns AX=handle 1. One handle receives every frame,
;                          so a program must check the frame's EtherType itself.
;   AH=3  release_type    BX=handle
;   AH=4  send_pkt        DS:SI = frame, CX = length (14..1514)
;   AH=5  terminate       BX=handle
;   AH=6  get_address     BX=handle, ES:DI = buffer, CX = its size. Returns CX=6.
; Errors: CF set and DH = error code (1 bad handle, 2 no class, 3 no type, 4 no number,
;         11 bad command, 12 cannot send).
;
; The receiver is called far with AX=1, BX=1, CX=frame length, DS:SI = the frame, which
; it must copy out before returning. DS is this driver's segment.
;
; Build: nasm -f bin -o NETDRV.COM NETDRV.ASM
        org 100h

PKT_INT         equ 60h             ; packet driver vector
CARD_IRQ        equ 3               ; the card's line on the master PIC
CARD_VEC        equ 08h + CARD_IRQ  ; 0Bh
SVC             equ 7Eh             ; card services
MAXFRAME        equ 1514
RXSIZE          equ 1536

start:
        jmp install

; ---- the packet driver entry point (INT 60h). The signature must sit at offset 3.
pkt_vec:
        jmp short pkt_handler
        nop
        db 'PKT DRVR', 0

pkt_handler:
        cmp ah, 1
        je h_info
        cmp ah, 2
        je h_access
        cmp ah, 3
        je h_release
        cmp ah, 4
        je h_send
        cmp ah, 5
        je h_terminate
        cmp ah, 6
        je h_getaddr
        mov dh, 11                  ; bad command
        jmp done_err

h_info:
        mov bx, 0109h               ; version 1.9
        mov ch, 1                   ; class: Ethernet
        mov cl, 0
        xor dx, dx
        jmp done_ok

h_access:
        cmp al, 1                   ; Ethernet only
        jne .noclass
        cmp bx, 0FFFFh
        je .typeok
        cmp bx, 0800h               ; IPv4 is what the card carries
        jne .notype
.typeok:
        cmp dl, 0                   ; one card: number 0
        jne .nonumber
        mov [cs:recv_off], di       ; the caller's DS is in force here, so reach our data via CS
        mov [cs:recv_seg], es
        mov ax, 1                   ; handle
        jmp done_ok
.noclass:
        mov dh, 2
        jmp done_err
.notype:
        mov dh, 3
        jmp done_err
.nonumber:
        mov dh, 4
        jmp done_err

h_release:
h_terminate:
        cmp bx, 1
        jne .badhandle
        mov word [cs:recv_off], 0
        mov word [cs:recv_seg], 0
        jmp done_ok
.badhandle:
        mov dh, 1
        jmp done_err

h_send:
        cmp cx, MAXFRAME
        ja .cant
        cmp cx, 14
        jb .cant
        mov ah, 4                   ; card: transmit DS:SI, CX bytes
        int SVC
        jmp done_ok
.cant:
        mov dh, 12
        jmp done_err

h_getaddr:
        cmp bx, 1
        jne .badhandle
        cmp cx, 6
        jb .cant
        mov ah, 3                   ; card: its MAC into ES:DI
        int SVC
        mov cx, 6
        jmp done_ok
.badhandle:
        mov dh, 1
        jmp done_err
.cant:
        mov dh, 12
        jmp done_err

; Return with carry clear, or set, by changing the FLAGS image on the stack.
; At this point the stack holds: [sp]=IP, [sp+2]=CS, [sp+4]=FLAGS (plus BP we pushed).
done_ok:
        push bp
        mov bp, sp
        and word [bp+6], 0FFFEh    ; clear CF
        pop bp
        iret

done_err:
        push bp
        mov bp, sp
        or word [bp+6], 0001h      ; set CF
        pop bp
        iret

; ---- the card's interrupt: pull every waiting frame and pass it to the receiver.
irq_isr:
        push ax
        push bx
        push cx
        push dx
        push si
        push di
        push bp
        push ds
        push es
.drain:
        mov ax, cs
        mov ds, ax
        mov es, ax
        mov di, rx_buf
        mov cx, RXSIZE
        mov ah, 2                   ; card: next frame into ES:DI
        int SVC
        jcxz .done
        cmp word [recv_seg], 0      ; nobody receiving: discard
        je .drain
        mov si, rx_buf
        mov ax, 1                   ; packet received
        mov bx, 1                   ; handle
        call far [recv_off]         ; the receiver copies the frame out
        jmp .drain
.done:
        mov al, 20h                 ; end of interrupt for the master PIC
        out 20h, al
        pop es
        pop ds
        pop bp
        pop di
        pop si
        pop dx
        pop cx
        pop bx
        pop ax
        iret

; ---- resident data (inside the resident part, so it stays after the install code goes)
recv_off:   dw 0
recv_seg:   dw 0
rx_buf:     times RXSIZE db 0
msg:        db 'DOSland network packet driver installed (INT 60h, IRQ 3)', 13, 10, '$'

resident_end:

; ---- install (runs once, then the program ends and leaves the driver resident)
install:
        mov ax, cs
        mov es, ax
        mov ah, 3                   ; check the card is there: its address
        mov di, rx_buf              ; any scratch space will do for the 6 bytes
        int SVC
        xor ax, ax
        mov es, ax
        mov ax, pkt_vec
        mov [es:PKT_INT*4], ax
        mov ax, cs
        mov [es:PKT_INT*4+2], ax
        mov ax, irq_isr
        mov [es:CARD_VEC*4], ax
        mov ax, cs
        mov [es:CARD_VEC*4+2], ax
        in al, 21h                  ; unmask IRQ 3
        and al, 0F7h
        out 21h, al
        mov dx, msg
        mov ah, 9
        int 21h
        mov dx, resident_end        ; bytes to keep, from the start of the PSP...
        add dx, 15
        shr dx, 4                   ; ...rounded up to paragraphs
        mov ax, 3100h
        int 21h
