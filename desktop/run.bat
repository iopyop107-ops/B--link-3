@echo off
setlocal
set ROOT=%~dp0..
if not exist "%ROOT%\desktop\venv" py -3 -m venv "%ROOT%\desktop\venv"
call "%ROOT%\desktop\venv\Scripts\activate.bat"
python -m pip install -r "%ROOT%\desktop\requirements.txt"
if not exist "%ROOT%\desktop\build\Release\blink.exe" (
  if "%VCPKG_ROOT%"=="" (
    echo Set VCPKG_ROOT after installing vcpkg and running: vcpkg install libsodium:x64-windows
    exit /b 1
  )
  cmake -S "%ROOT%\desktop" -B "%ROOT%\desktop\build" -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE="%VCPKG_ROOT%\scripts\buildsystems\vcpkg.cmake" -DVCPKG_TARGET_TRIPLET=x64-windows
  if errorlevel 1 exit /b 1
  cmake --build "%ROOT%\desktop\build" --config Release
  if errorlevel 1 exit /b 1
)
set BLINK_BIN=%ROOT%\desktop\build\Release\blink.exe
python "%ROOT%\desktop\app.py"
