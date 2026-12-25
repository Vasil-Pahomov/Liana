@echo off
rem Builds the debug APK of Liana Mapper, installs it on a phone connected over ADB (USB or Wi-Fi) and starts it.
rem
rem   install-phone.bat [--no-build] [--no-start] [serial]
rem
rem   --no-build  install the APK of the last build instead of building it again
rem   --no-start  do not start the app after installing it
rem   serial      the device to install on, as "adb devices" lists it. Needed only when several phones are
rem               connected: with one device it is that one, with one phone and emulators it is the phone.
rem
rem adb comes from sdk.dir in local.properties, else ANDROID_HOME, ANDROID_SDK_ROOT, the default SDK folder or
rem the PATH. An update keeps the sessions and maps saved in the app.
setlocal EnableExtensions EnableDelayedExpansion

set "ROOT=%~dp0"
set "APP_ID=io.github.vasilpahomov.lianamapper"
set "ACTIVITY=io.github.vasilpahomov.lianamapper.app.MainActivity"
set "APK=%ROOT%app\build\outputs\apk\debug\app-debug.apk"
set "LOG=%TEMP%\liana-mapper-install.log"
set "BUILD=1"
set "START=1"
set "SERIAL="

rem ------------------------------------------------------------------------------------------- arguments
:args
if "%~1"=="" goto args_done
set "ARG=%~1"
if /i "!ARG!"=="--no-build" (
    set "BUILD=0"
) else if /i "!ARG!"=="--no-start" (
    set "START=0"
) else if /i "!ARG!"=="--help" (
    goto usage
) else if /i "!ARG!"=="-h" (
    goto usage
) else if "!ARG!"=="/?" (
    goto usage
) else if "!ARG:~0,1!"=="-" (
    echo Unknown option: !ARG!
    goto usage_error
) else if defined SERIAL (
    echo Only one device can be given.
    goto usage_error
) else (
    set "SERIAL=!ARG!"
)
shift
goto args
:args_done

rem ------------------------------------------------------------------------------------------------- adb
rem local.properties may escape ":" and "\" the way Android Studio writes it: sdk.dir=C\:\\Users\\...
set "ADB_DIR="
set "SDK="
if exist "%ROOT%local.properties" (
    for /f "usebackq tokens=1,* delims==" %%a in ("%ROOT%local.properties") do (
        if "%%a"=="sdk.dir" set "SDK=%%b"
    )
)
if defined SDK (
    set "SDK=!SDK:\\=\!"
    set "SDK=!SDK:\:=:!"
    set "SDK=!SDK:/=\!"
    if exist "!SDK!\platform-tools\adb.exe" set "ADB_DIR=!SDK!\platform-tools"
)
if not defined ADB_DIR if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB_DIR=%ANDROID_HOME%\platform-tools"
if not defined ADB_DIR if defined ANDROID_SDK_ROOT if exist "%ANDROID_SDK_ROOT%\platform-tools\adb.exe" set "ADB_DIR=%ANDROID_SDK_ROOT%\platform-tools"
if not defined ADB_DIR if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ADB_DIR=%LOCALAPPDATA%\Android\Sdk\platform-tools"
if not defined ADB_DIR for /f "delims=" %%p in ('where adb.exe 2^>nul') do if not defined ADB_DIR set "ADB_DIR=%%~dpp"
if not defined ADB_DIR (
    echo adb was not found. Install the Android SDK Platform-Tools, or set sdk.dir in local.properties
    echo or the ANDROID_HOME variable to the Android SDK folder.
    goto fail
)
rem first in the PATH: plain "adb" then runs this one, and a folder with brackets in its name needs no quoting
set "PATH=%ADB_DIR%;%PATH%"

rem ----------------------------------------------------------------------------------------------- build
if "%BUILD%"=="1" (
    echo Building the debug APK...
    call "%ROOT%gradlew.bat" -p "%ROOT%." :app:assembleDebug
    if errorlevel 1 (
        echo The build failed.
        goto fail
    )
)
if not exist "%APK%" (
    echo There is no APK at "%APK%".
    echo Run the script without --no-build.
    goto fail
)

rem ---------------------------------------------------------------------------------------------- device
adb start-server >nul 2>&1
set /a ONLINE=0, PHONES=0
set "ANY="
set "PHONE="
set "SERIAL_STATE="
set "NOT_READY="
for /f "skip=1 tokens=1,2" %%a in ('adb devices') do (
    if "%%a"=="!SERIAL!" set "SERIAL_STATE=%%b"
    if "%%b"=="device" (
        set /a ONLINE+=1
        set "ANY=%%a"
        set "NAME=%%a"
        if /i not "!NAME:~0,9!"=="emulator-" (
            set /a PHONES+=1
            set "PHONE=%%a"
        )
    ) else (
        set "NOT_READY=!NOT_READY! %%a [%%b]"
    )
)

set "TARGET="
if defined SERIAL (
    if "!SERIAL_STATE!"=="device" (
        set "TARGET=!SERIAL!"
    ) else if defined SERIAL_STATE (
        echo Device !SERIAL! is not ready: !SERIAL_STATE!.
        goto not_ready
    ) else (
        echo Device !SERIAL! is not connected.
        goto devices
    )
) else if !ONLINE!==0 (
    echo No device is ready.
    goto not_ready
) else if !ONLINE!==1 (
    set "TARGET=!ANY!"
) else if !PHONES!==1 (
    set "TARGET=!PHONE!"
) else (
    echo Several devices are connected. Give the one to install on: install-phone.bat SERIAL
    goto devices
)

rem --------------------------------------------------------------------------------------------- install
set "MODEL="
for /f "delims=" %%m in ('adb -s %TARGET% shell getprop ro.product.model') do set "MODEL=%%m"
echo Installing on !MODEL! [!TARGET!]. If the phone asks to allow the installation, allow it.
adb -s %TARGET% install -r -d "%APK%" >"%LOG%" 2>&1
set "RESULT=%ERRORLEVEL%"
type "%LOG%"
findstr /c:"Success" "%LOG%" >nul || set "RESULT=1"
if not "%RESULT%"=="0" (
    findstr /c:"INSTALL_FAILED_UPDATE_INCOMPATIBLE" "%LOG%" >nul && (
        echo The phone has this app signed with another key, for example built on another computer.
        echo Remove it first: adb -s !TARGET! uninstall %APP_ID%
        echo That also deletes the sessions and maps saved in the app on this phone.
    )
    findstr /c:"INSTALL_FAILED_USER_RESTRICTED" "%LOG%" >nul && (
        echo The phone did not allow the installation. On Xiaomi phones turn on "Install via USB"
        echo in the developer options, then confirm the installation on the phone.
    )
    findstr /c:"INSTALL_FAILED_OLDER_SDK" "%LOG%" >nul && (
        echo The app needs Android 8.0 or newer.
    )
    findstr /c:"INSTALL_FAILED_INSUFFICIENT_STORAGE" "%LOG%" >nul && (
        echo There is not enough free space on the phone.
    )
    echo The installation failed.
    del "%LOG%" >nul 2>&1
    goto fail
)
del "%LOG%" >nul 2>&1

rem ----------------------------------------------------------------------------------------------- start
if "%START%"=="1" (
    adb -s %TARGET% shell am start -n %APP_ID%/%ACTIVITY%
    if errorlevel 1 (
        echo Installed, but the app could not be started: start it on the phone.
    ) else (
        echo Installed and started.
    )
) else (
    echo Installed.
)
exit /b 0

rem ------------------------------------------------------------------------------------------ the errors
:not_ready
if defined NOT_READY (
    echo Not ready:!NOT_READY!
    echo   unauthorized: unlock the phone and allow USB debugging for this computer in the dialog on it.
    echo   offline: unplug the cable and plug it in again, or run: adb kill-server
) else (
    echo Connect the phone with a USB cable, turn on USB debugging in its developer options and allow
    echo this computer on the phone. Over Wi-Fi, connect it first: adb pair, then adb connect.
)
goto devices

:devices
echo.
adb devices -l
goto fail

:usage
echo Builds Liana Mapper and installs it on a phone connected over ADB, then starts it.
echo.
echo   install-phone.bat [--no-build] [--no-start] [serial]
echo.
echo   --no-build  install the APK of the last build instead of building it again
echo   --no-start  do not start the app after installing it
echo   serial      the device to install on, as "adb devices" lists it; needed only when several
echo               phones are connected
exit /b 0

:usage_error
echo Usage: install-phone.bat [--no-build] [--no-start] [serial]
goto fail

:fail
rem A window opened by a double click closes at once: keep the message on the screen. Explorer starts a batch
rem file as cmd /c ""file.bat" ", while a terminal never ends the command line with a quoted space.
set "CL=!CMDCMDLINE!"
set "CL=!CL:"=#!"
if "!CL:~-3!"=="# #" pause
exit /b 1
