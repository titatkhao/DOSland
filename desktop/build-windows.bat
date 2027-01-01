@echo off
rem Builds the Windows version of DOSland into build\windows\DOSland.jar.
rem Needs a JDK 17 or newer (javac and jar on the PATH). Run it from anywhere.
setlocal
cd /d "%~dp0\.."
if not exist build\windows\classes mkdir build\windows\classes
javac --release 17 -encoding UTF-8 -nowarn -sourcepath app\src\main\java -d build\windows\classes desktop\src\com\dosland\desktop\*.java
if errorlevel 1 goto failed
jar --create --file build\windows\DOSland.jar --main-class com.dosland.desktop.DosLandApp -C build\windows\classes .
if errorlevel 1 goto failed
echo Built build\windows\DOSland.jar
exit /b 0
:failed
echo Build failed.
exit /b 1
