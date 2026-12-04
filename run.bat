@echo off
setlocal enabledelayedexpansion
pushd "%~dp0"

set "JAVA_BIN="
set "JAVAW_BIN="

REM Check if current JAVA_HOME or PATH java is Java 23+ (required by JavaFX 25 / class file v67)
call :check_java "%JAVA_HOME%\bin\java.exe"
if not defined JAVA_BIN (
    for /f "delims=" %%J in ('where java 2^>nul') do (
        if not defined JAVA_BIN call :check_java "%%J"
    )
)
if not defined JAVA_BIN (
    for %%D in (
        "C:\Program Files\Zulu\zulu-25"
        "C:\Program Files\Java\jdk-25"
        "C:\Program Files\Eclipse Adoptium\jdk-25"
    ) do (
        if not defined JAVA_BIN call :check_java "%%~D\bin\java.exe"
    )
)

if not defined JAVA_BIN (
    echo ERROR: ProtoForm requires Java 23 or newer ^(Java 25 LTS recommended^), because JavaFX 25 uses class file version 67.
    echo Current terminal appears to be using an older Java version ^(e.g., Java 21^).
    echo Set JAVA_HOME to your JDK 25 directory or open a fresh terminal with JDK 25 on PATH.
    popd
    exit /b 1
)

for %%I in ("!JAVA_BIN!") do set "JAVA_BIN_DIR=%%~dpI"
set "JAVAW_BIN=!JAVA_BIN_DIR!javaw.exe"
set "PATH=!JAVA_BIN_DIR!;%PATH%"

echo Building ProtoForm...
call sbt assembly
if errorlevel 1 (
    echo Build failed.
    popd
    exit /b 1
)

set "JAR_PATH="
for /f "delims=" %%F in ('dir /b /o-d "%~dp0target\scala-3.3.7\protoform-*.jar" 2^>nul') do (
    if not defined JAR_PATH set "JAR_PATH=%~dp0target\scala-3.3.7\%%F"
)
if not defined JAR_PATH (
    echo Expected JAR not found in: "%~dp0target\scala-3.3.7\"
    popd
    exit /b 1
)

echo Launching ProtoForm...
start "" "!JAVAW_BIN!" -jar "%JAR_PATH%"
popd
exit /b 0

:check_java
set "CAND=%~1"
if not exist "%CAND%" exit /b 0
for /f "usebackq tokens=1-3" %%A in (`""%CAND%" -version 2>&1"`) do (
    if /i "%%B"=="version" (
        set "VER=%%~C"
        for /f "tokens=1 delims=." %%M in ("!VER!") do (
            if %%M GEQ 23 (
                set "JAVA_BIN=%CAND%"
            )
        )
    )
)
exit /b 0
