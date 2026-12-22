@echo off
setlocal EnableExtensions
rem ---------------------------------------------------------------------------
rem Builds the Liana firmware and the LittleFS image, then uploads both.
rem
rem   deploy.bat [ota [ip-or-host] [env]] upload over WiFi (ArduinoOTA), the default method; the host is
rem                                       the IP or liana-xxxxxx.local (printed to the COM port at startup),
rem                                       192.168.0.165 when omitted (set OTA_HOST to change the default;
rem                                       pass "" as the host to keep the default and still choose env)
rem   deploy.bat serial [COMx] [env]      upload over the COM port (auto-detected when omitted)
rem
rem   env defaults to nodemcuv2, see platformio.ini for the list (esp32dev, d1_mini, ...).
rem   OTA password: the firmware default is used unless OTA_PASSWORD is set in the environment.
rem   OTA host port: the unit connects back to this PC on a TCP port that espota listens on. espota
rem   picks a random one, which on Windows may fall into a range reserved by Hyper-V/WSL ("Listen
rem   Failed"), so the script asks Windows for a free port; set OTA_HOST_PORT to use a fixed one.
rem
rem OTA notes: the firmware starts its OTA listener only after POST /ota (the "OTA" button of the
rem web interface), and the unit reboots after every upload. So the script arms OTA before the
rem firmware upload and once more before the file system upload, waiting for the unit to come
rem back in between. The firmware goes first so that a file system of a new layout is written
rem for the firmware that understands it, and so that it has copied the settings and the LED map
rem out of the file system (src/backup.h) before the image erases them: it does so when it starts.
rem ---------------------------------------------------------------------------

cd /d "%~dp0"

set "METHOD=%~1"
set "TARGET=%~2"
set "ENV=%~3"
if "%METHOD%"=="" set "METHOD=ota"
if "%ENV%"=="" set "ENV=nodemcuv2"
if not defined OTA_HOST set "OTA_HOST=192.168.0.15"
if not defined OTA_PASSWORD set "OTA_PASSWORD=123OtA!_456"
if /i "%METHOD%"=="ota" if "%TARGET%"=="" set "TARGET=%OTA_HOST%"

if /i "%METHOD%"=="serial" goto build
if /i "%METHOD%"=="ota" goto build
echo Usage:
echo   deploy.bat [ota [ip-or-host] [env]]   (host defaults to %OTA_HOST%)
echo   deploy.bat serial [COMx] [env]
echo Examples:
echo   deploy.bat
echo   deploy.bat ota liana-a1b2c3.local esp32dev
echo   deploy.bat ota "" esp32dev
echo   deploy.bat serial COM5
pause
exit /b 2

:build
where pio >NUL 2>&1 || (
  if exist "%USERPROFILE%\.platformio\penv\Scripts" set "PATH=%USERPROFILE%\.platformio\penv\Scripts;%PATH%"
)
where pio >NUL 2>&1 || (echo pio was not found in PATH, install PlatformIO Core first & exit /b 1)

echo === [1/4] Building firmware (%ENV%)
call pio run -e %ENV% || goto fail
echo === [2/4] Building the file system image
call pio run -e %ENV% -t buildfs || goto fail

if /i "%METHOD%"=="ota" goto ota

:serial
set "PORTARG="
if not "%TARGET%"=="" set "PORTARG=--upload-port %TARGET%"
echo === [3/4] Uploading firmware over the COM port %TARGET%
call pio run -e %ENV% -t upload %PORTARG% || goto fail
echo === [4/4] Uploading the file system over the COM port %TARGET%
call pio run -e %ENV% -t uploadfs %PORTARG% || goto fail
goto done

:ota
set "PLATFORMIO_UPLOAD_PROTOCOL=espota"
set "PLATFORMIO_UPLOAD_PORT=%TARGET%"
call :arm || goto fail
call :hostport || goto fail
echo === [3/4] Uploading firmware over OTA to %TARGET%
call pio run -e %ENV% -t upload || goto otafail
call :waitup || goto fail
call :arm || goto fail
call :hostport || goto fail
echo === [4/4] Uploading the file system over OTA to %TARGET%
call pio run -e %ENV% -t uploadfs || goto otafail
goto done

:arm
echo === Arming OTA on %TARGET% (POST /ota)
curl -s -f --connect-timeout 5 -o NUL -X POST "http://%TARGET%/ota" || (echo Could not reach http://%TARGET%/ota & exit /b 1)
ping -n 3 127.0.0.1 >NUL
exit /b 0

:hostport
set "HOST_PORT=%OTA_HOST_PORT%"
if not defined HOST_PORT for /f %%p in ('powershell -NoProfile -Command "$l=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Any,0); $l.Start(); $l.LocalEndpoint.Port; $l.Stop()"') do set "HOST_PORT=%%p"
if not defined HOST_PORT (echo Could not find a free TCP port for espota & exit /b 1)
set "PLATFORMIO_UPLOAD_FLAGS=--auth=%OTA_PASSWORD%, --port=8266, --host_port=%HOST_PORT%"
exit /b 0

:waitup
echo === Waiting for %TARGET% to reboot
set /a TRIES=0
:waitloop
ping -n 4 127.0.0.1 >NUL
curl -s -f --connect-timeout 5 -o NUL "http://%TARGET%/api/state" && exit /b 0
set /a TRIES+=1
if %TRIES% geq 30 (echo %TARGET% did not come back within 2 minutes & exit /b 1)
goto waitloop

:otafail
echo.
echo OTA upload failed. Typical causes, by the espota message above:
echo   "Listen Failed": espota could not open TCP port %HOST_PORT% on this PC, e.g. it is reserved
echo     ^(netsh int ipv4 show excludedportrange protocol=tcp^). Set OTA_HOST_PORT to another port.
echo   "No response from device", the unit prints "OTA-Error[2]: Connect Failed": the unit could not
echo     connect back to this PC, the Windows firewall dropped it. Typical cause: the WiFi network of
echo     this PC has the Public profile, where "Block all incoming connections" is on. Switch it to
echo     Private ^(Settings - Network - WiFi - the network - Private network^).
goto fail

:fail
echo.
echo *** deploy FAILED
pause
exit /b 1

:done
echo.
echo === Done: firmware and file system uploaded (%ENV%, %METHOD% %TARGET%)
pause
exit /b 0
