; NETTEST.COM: checks the packet driver end to end from DOS.
;   1. Finds the packet driver at INT 60h and registers a receiver.
;   2. Sends an ARP request for the gateway (10.0.2.2) and waits for the reply.
;   3. Sends a DNS query for "localhost" to 10.0.2.3 and waits for an answer.
; Prints ARP OK / DNS OK, or the step that failed. Needs NETDRV.COM loaded first.
; Build: nasm -f bin -o NETTEST.COM NETTEST.ASM
        org 100h

PKT_INT         equ 60h

start:
        xor ax, ax
        mov es, ax
        mov di, [es:PKT_INT*4]
        mov ax, [es:PKT_INT*4+2]
        mov es, ax
        add di, 3
        mov si, sig
        mov cx, 8
        cld
        repe cmpsb                  ; "PKT DRVR" at the vector's offset 3?
        je driver_ok                ; short jumps only: this CPU has no 386 near jumps
        jmp no_driver
driver_ok:

        push cs
        pop es
        mov ah, 2                   ; access_type: IP and everything else
        mov al, 1
        mov bx, 0FFFFh
        xor dl, dl
        mov di, receiver
        int PKT_INT
        jc access_failed

        mov ah, 6                   ; get_address
        mov bx, 1
        mov cx, 6
        push cs
        pop es
        mov di, mymac
        int PKT_INT
        jc access_failed

        push cs
        pop es
        mov si, mymac               ; our MAC into both frames
        mov di, arp_frame + 6
        mov cx, 6
        rep movsb
        mov si, mymac
        mov di, arp_frame + 22
        mov cx, 6
        rep movsb
        mov si, mymac
        mov di, dns_frame + 6
        mov cx, 6
        rep movsb

        mov ah, 4                   ; send the ARP request
        mov si, arp_frame
        mov cx, arp_end - arp_frame
        int PKT_INT
        mov si, got_arp
        call wait_flag
        jc arp_timeout
        mov dx, msg_arp_ok
        jmp show_and_next

arp_timeout:
        mov dx, msg_arp_fail
        jmp show_and_next

show_and_next:
        mov ah, 9
        int 21h

        mov ah, 4                   ; now the DNS query
        mov si, dns_frame
        mov cx, dns_end - dns_frame
        int PKT_INT
        mov si, got_dns
        call wait_flag
        jc dns_timeout
        mov dx, msg_dns_ok
        jmp finish

dns_timeout:
        mov dx, msg_dns_fail
finish:
        mov ah, 9
        int 21h
        mov ax, 4C00h
        int 21h

no_driver:
        mov dx, msg_no_driver
        jmp print_exit
access_failed:
        mov dx, msg_access
print_exit:
        mov ah, 9
        int 21h
        mov ax, 4C01h
        int 21h

; SI = a flag byte the receiver sets. Waits about three seconds (BIOS ticks). CF set on timeout.
wait_flag:
        mov ah, 0
        int 1Ah
        mov [t0], dx
.w:     cmp byte [si], 0
        jne .yes
        mov ah, 0
        int 1Ah
        mov ax, dx
        sub ax, [t0]
        cmp ax, 60
        jb .w
        stc
        ret
.yes:   clc
        ret

; Receiver, called far by the driver: AX=1, DS:SI = frame, CX = length.
; The driver's segment is in DS, so this code reaches its own data through CS.
receiver:
        cmp ax, 1
        jne .ret
        cmp word [si+12], 0608h     ; EtherType ARP (08 06)
        jne .notarp
        cmp word [si+20], 0200h     ; ARP reply (00 02)
        jne .ret
        mov byte [cs:got_arp], 1
        retf
.notarp:
        cmp word [si+12], 0008h     ; EtherType IPv4 (08 00)
        jne .ret
        cmp byte [si+23], 17        ; UDP
        jne .ret
        cmp word [si+34], 3500h     ; from port 53 (00 35)
        jne .ret
        cmp word [si+48], 0100h     ; at least one answer (00 01)
        jne .ret
        mov byte [cs:got_dns], 1
.ret:
        retf

sig:            db 'PKT DRVR'
got_arp:        db 0
got_dns:        db 0
t0:             dw 0
mymac:          times 6 db 0

msg_arp_ok:     db 'ARP OK', 13, 10, '$'
msg_arp_fail:   db 'ARP FAIL: no reply from the gateway', 13, 10, '$'
msg_dns_ok:     db 'DNS OK', 13, 10, '$'
msg_dns_fail:   db 'DNS FAIL: no answer', 13, 10, '$'
msg_no_driver:  db 'No packet driver at INT 60h (run NETDRV first)', 13, 10, '$'
msg_access:     db 'The packet driver refused access_type', 13, 10, '$'

; ARP request for 10.0.2.2 (42 bytes). The MAC fields are filled in at run time.
arp_frame:
        db 0FFh, 0FFh, 0FFh, 0FFh, 0FFh, 0FFh   ; to: broadcast
        db 0, 0, 0, 0, 0, 0                     ; from: our MAC (patched)
        db 08h, 06h                             ; EtherType ARP
        db 00h, 01h, 08h, 00h, 06h, 04h, 00h, 01h
        db 0, 0, 0, 0, 0, 0                     ; sender MAC (patched)
        db 10, 0, 2, 15                         ; sender IP
        db 0, 0, 0, 0, 0, 0                     ; target MAC
        db 10, 0, 2, 2                          ; target IP: the gateway
arp_end:

; DNS query for "localhost" (A record) to 10.0.2.3:53, from UDP port 4000 (69 bytes).
dns_frame:
        db 52h, 55h, 0Ah, 00h, 02h, 02h         ; to: the gateway's MAC
        db 0, 0, 0, 0, 0, 0                     ; from: our MAC (patched)
        db 08h, 00h                             ; EtherType IPv4
        db 45h, 00h                             ; IPv4, header length 20
        db 00h, 37h                             ; total length 55
        db 00h, 01h, 00h, 00h                   ; identification, no fragments
        db 40h, 11h                             ; time to live, protocol 17 (UDP)
        db 00h, 00h                             ; header checksum (not checked by the gateway)
        db 10, 0, 2, 15                         ; from: the guest
        db 10, 0, 2, 3                          ; to: the DNS proxy
        db 0Fh, 0A0h                            ; UDP source port 4000
        db 00h, 35h                             ; UDP destination port 53
        db 00h, 23h                             ; UDP length 35
        db 00h, 00h                             ; UDP checksum (optional for IPv4)
        db 12h, 34h                             ; DNS id
        db 01h, 00h                             ; flags: recursion desired
        db 00h, 01h, 00h, 00h, 00h, 00h, 00h, 00h ; one question
        db 9, 'localhost', 0                    ; the name
        db 00h, 01h                             ; type A
        db 00h, 01h                             ; class IN
dns_end:
