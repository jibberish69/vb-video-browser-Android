@echo off
setlocal
title VB PC Vault
pushd "%~dp0" || goto :extract
if not exist "vault_start.py" goto :extract
if not exist "vault_gui.py" goto :extract
if not exist "words.txt" goto :extract

if exist ".vb-runtime\pyvenv.cfg" if exist ".vb-runtime\Scripts\python.exe" (
    ".vb-runtime\Scripts\python.exe" -I -c "import sys, tkinter; sys.exit(sys.version_info < (3, 12))" >nul 2>&1
    if not errorlevel 1 goto :local
)
py -3 -I -c "import sys, tkinter; sys.exit(sys.version_info < (3, 12))" >nul 2>&1
if not errorlevel 1 goto :launcher
python -I -c "import sys, tkinter; sys.exit(sys.version_info < (3, 12))" >nul 2>&1
if not errorlevel 1 goto :python
echo Install or repair Python 3.12 or newer from python.org with Tcl/Tk and pip.
echo Enable the Python launcher or Add Python to PATH, then try again.
goto :error

:local
".vb-runtime\Scripts\python.exe" -I vault_start.py
goto :finish
:launcher
py -3 -I vault_start.py
goto :finish
:python
python -I vault_start.py
:finish
if errorlevel 1 goto :error
popd
exit /b 0

:extract
echo Extract the complete ZIP to a writable folder before starting VB PC Vault.
:error
pause
exit /b 1
