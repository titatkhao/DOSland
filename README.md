# DOSland

A native Android terminal that runs MS-DOS 6.22 on a built-in Intel 8086/80186 PC emulator.

You get a black screen of text like Termux, an extra-keys bar above the keyboard (Esc, Tab, sticky Ctrl and Alt, arrows, F1–F12, and more), and hardware keyboards that work the way they do in Termux.

No WebView, no browser, no network. The emulator and the screen are plain Android/Java code.

## How it works

- **CPU:** an 8086 real-mode interpreter with the 80186 additions (ENTER, PUSHA, IMUL with immediate, and so on). It is in `app/src/main/java/com/dosland/emu/Cpu.java`. MS-DOS 6.22's boot files and COMMAND.COM run on it unchanged.
- **BIOS:** the BIOS services are written in Java (`Bios.java`): video (INT 10h), disk (INT 13h), keyboard (INT 16h), clock (INT 1Ah) and memory size. DOS reaches them through the normal interrupt vectors, so DOS's own INT 21h code runs from the floppy image.
- **Machine:** 1 MB of RAM, one floppy drive (A:) and a timer driven by the real clock (`Machine.java`).
- **Screen:** `TerminalView` draws the 80×25 VGA text buffer with the 16-colour palette and code page 437 box-drawing characters.
- **Keyboard:** `Keys.java` turns Android key events into BIOS keystrokes (ASCII plus scan code). `MainActivity` adds sticky CTRL and ALT for the extra-keys bar.
- **Disk:** `app/src/main/assets/dos/dosland-boot.img` is your MS-DOS 6.22 boot floppy, with its CONFIG.SYS and AUTOEXEC.BAT replaced by a minimal pair (no HIMEM, no CD driver).

## Build on Linux

You need JDK 17, `zip`, `unzip`, and the Android SDK command-line tools. Install the SDK packages once:

```sh
sdkmanager --licenses
sdkmanager "platforms;android-34" "build-tools;34.0.0"
```

Then run these commands from the repository root. Set `SDK` to your Android SDK folder, for example `~/Android/Sdk`:

```sh
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
rm -rf build && mkdir -p build/classes build/dex

# 1. Package the manifest and assets
"$BT/aapt2" link -o build/unsigned.apk -I "$JAR" \
  --manifest app/src/main/AndroidManifest.xml -A app/src/main/assets \
  --min-sdk-version 24 --target-sdk-version 34

# 2. Compile the Java code
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -g -cp "$JAR" -d build/classes \
  $(find app/src/main/java -name '*.java')
jar --create --file build/classes.jar -C build/classes .

# 3. Convert to DEX
"$BT/d8" --min-api 24 --lib "$JAR" --output build/dex build/classes.jar

# 4. Add classes.dex to the package
(cd build/dex && zip -q -j ../unsigned.apk classes.dex)

# 5. Sign with a debug key (created once) and write DOSland.apk
[ -f ~/.dosland-debug.keystore ] || keytool -genkeypair -keystore ~/.dosland-debug.keystore \
  -storepass android -keypass android -alias dosland -keyalg RSA -keysize 2048 \
  -validity 20000 -dname "CN=DOSland"
"$BT/apksigner" sign --ks ~/.dosland-debug.keystore --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias dosland --out DOSland.apk build/unsigned.apk
```

If step 3 fails, change `-g` to `-g:none` in step 2, then run steps 2 to 4 again.

The result is `DOSland.apk`. Install it on the phone and allow installs from unknown sources. The debug key means Android treats it as a development build.

## Windows version (`desktop/`)

The Windows version is a desktop window with the same MS-DOS screen, file menu and sound. It uses the same emulator code as the Android app. It has no extra-keys bar: use the physical keyboard. The PC menu has Reset, Send Break (Ctrl+C) and the original-disk restore.

Build it on Windows with a JDK 17 or newer:

```bat
desktop\build-windows.bat
```

This writes `build\windows\DOSland.jar`. Run it with `java -jar build\windows\DOSland.jar`. Put the assets folder (see below) in a folder named `dos` next to the jar.

To package it as a Windows program, use `jpackage` (it needs the WiX Toolset to make an `exe` installer). Copy the `dos` folder into `build\windows` first, so the installer includes it.

The saved disks are kept in `%LOCALAPPDATA%\DOSland`. Files you create in DOS stay there between runs.

Not tested on Windows yet: sound, the screen reader support (Java Access Bridge with NVDA), and the file dialogs.

## Assets (not in this repository)

The disk images and driver programs are not in this repository. Put them in `app/src/main/assets/dos/`, where the repository has a placeholder file that lists what is needed. Git ignores the image and program files there. The app needs them before it builds and runs:

- `dosland-boot.img`: the MS-DOS 6.22 boot floppy. Use your own copy of the disk.
- `dosland-c.img`: the C: hard disk with MS-DOS installed. Build it with `tools/make-c-drive.py <MS-DOS_6.22.iso> <dosland-boot.img> <output.img>`.
- `dosland-d.img`: an empty D: data disk.
- `MOUSE.COM`, `NETDRV.COM`, `XMSDRV.COM`: build each from its source in `tools/` with NASM, for example `nasm -f bin -o MOUSE.COM tools/MOUSE.ASM`.

Only use MS-DOS files you have the rights to.

## Test the emulator on a computer (no Android needed)

```sh
javac -d out app/src/main/java/com/dosland/emu/*.java tools/SelfTest.java
java -cp out SelfTest app/src/main/assets/dos/dosland-boot.img
```

The self-test boots DOS, types VER, ECHO, MEM, DIR and EDIT one key at a time, and checks the screen after each. `tools/ConsoleBoot.java` is a simpler driver that prints the screen.

## Controls

- **Tap the screen** to show the keyboard. Back hides the keyboard first; a second Back leaves the app.
- **Extra-keys bar** (scroll it sideways):
  - `⌨` shows or hides the keyboard.
  - `CTRL` and `ALT` are sticky: tap one, then a key, and it applies to that key only.
  - `ESC`, `TAB`, `- / \ | ~ : =`, `HOME ↑ END PGUP ← ↓ → PGDN`, `DEL INS BKSP ENTER`, `F1`–`F12`.
  - `A−` and `A+` change the text size. The size is remembered.
  - `RESET` restarts the emulated PC.
- **Hardware keyboards** send real keystrokes, including Ctrl+C, Alt combinations, arrows and function keys.
- **Dragging** pans the screen sideways when it is zoomed in.

## Limits

- **Nothing you create is saved.** The floppy is loaded into memory when the app starts, so files you create or change disappear when you restart. Writing to a real file on the device is the next step.
- **Only 8086/80186 code runs.** Programs that need 286 or 386 instructions, protected mode or extended memory (for example HIMEM or Windows 3.x) will stop with an "Emulator stopped" message. RESET starts again.
- **Other graphics modes** (such as 640x480) show a notice instead of the picture. Text-mode programs and mode 13h work.
- **Sound Blaster 16 digital audio only:** DMA playback, mixer and IRQ 5 are emulated. AUTOEXEC.BAT sets BLASTER=A220 I5 D1 H5 T6 so programs find the card. FM music (OPL at 388h), recording and MIDI are not. The PC speaker is not emulated.
- **Graphics:** VGA mode 13h (320x200, 256 colours) with its palette. The BIOS answers VGA detection (INT 10h AX=1A00h), EGA information (AX=1200h BL=10h) and the palette calls (AH=10h). Other graphics modes are refused, not shown.
- **Mouse:** an INT 33h driver (MOUSE.COM) loaded from AUTOEXEC.BAT. A tap is a left click in graphics mode, and in text programs that use the mouse. Without a mouse program, a tap in text mode opens the keyboard as before. There is no mouse cursor in text mode; the program draws its own.
- **Keyboard:** Ctrl, Alt and Shift state are visible to DOS, and INT 16h stores keystrokes (AH=05h).
- **Network:** an Ethernet card on IRQ 3 with a packet driver (NETDRV.COM) at INT 60h, loaded from AUTOEXEC.BAT. The guest is at 10.0.2.15 with gateway 10.0.2.2 and DNS 10.0.2.3 (the layout QEMU uses). The gateway answers ARP and ping, relays UDP, resolves names with the phone's resolver, and carries each TCP connection over a real socket. Programs that use it need a DOS TCP/IP stack that speaks the packet driver interface, such as mTCP; that stack is not included in this build. The app requests the Internet permission for this.
- **No hard disk and no CD-ROM beyond the disks shown.** The CD driver in the original CONFIG.SYS needs IDE hardware, so the setup that ships here leaves it out.
- **Speed** depends on the phone. The emulator runs on the CPU in Java, so older phones will be slower than a desktop.
- **Not yet tested on a phone.** The emulator is tested on a computer (see above). The Android screen and keyboard code has been checked against the Android API signatures but has not been run on a device.

## Project layout

```
tools/SelfTest.java                               emulator regression test (any JVM)
tools/ConsoleBoot.java                            headless driver that prints the screen
app/src/main/AndroidManifest.xml
app/src/main/java/com/dosland/MainActivity.java   activity, emulator thread, extra-keys bar
app/src/main/java/com/dosland/TerminalView.java   text screen drawing, keyboard input
app/src/main/java/com/dosland/Keys.java           Android keys to BIOS keystrokes
app/src/main/java/com/dosland/emu/Cpu.java        8086/80186 CPU
app/src/main/java/com/dosland/emu/Bios.java       BIOS services in Java
app/src/main/java/com/dosland/emu/Machine.java    RAM, ports, timer, boot
desktop/src/com/dosland/desktop/   Windows version: window, screen, keys, sound, disks
app/src/main/assets/dos/dosland-boot.img          MS-DOS 6.22 boot floppy (yours)
```

Only use the MS-DOS image on a machine where you have the rights to it.

## Credits

The screen reader reads DOS text in the IBM PC screen fonts (DosFonts.java).
The bitmaps come from the pcface project (https://github.com/susam/pcface,
MIT License):

- moderndos-8x16 is CC0 (public domain), by Modern DOS.
- The oldschool-* fonts are the Oldschool PC Fonts by VileR
  (https://int10h.org/oldschool-pc-fonts/), licensed under CC BY-SA 4.0
  (https://creativecommons.org/licenses/by-sa/4.0/).
