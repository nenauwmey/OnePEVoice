@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
title OnePE Voice (Windows 10/11)

cd /d "%~dp0"

if exist "OnePEVoice.exe" (
    start "" "%~dp0OnePEVoice.exe" %*
    exit /b 0
)
if exist "dist\OnePEVoice.exe" (
    start "" "%~dp0dist\OnePEVoice.exe" %*
    exit /b 0
)

set "PY_CMD="
where py >nul 2>nul && py -3 -c "import sys; raise SystemExit(0 if sys.version_info >= (3,9) else 1)" >nul 2>nul && set "PY_CMD=py -3"
if not defined PY_CMD (
    where python >nul 2>nul && python -c "import sys; raise SystemExit(0 if sys.version_info >= (3,9) else 1)" >nul 2>nul && set "PY_CMD=python"
)

if not defined PY_CMD (
    echo [OnePE Voice] Python 3.9+ не найден.
    where winget >nul 2>nul
    if %errorlevel%==0 (
        echo [OnePE Voice] Пробую установить Python 3.12 через winget...
        winget install -e --id Python.Python.3.12 --accept-package-agreements --accept-source-agreements
        if %errorlevel%==0 (
            echo [OnePE Voice] Python установлен. Перезапусти OnePEVoice.bat.
            pause
            exit /b 0
        )
    )
    echo [OnePE Voice] Установи Python 3.12 с https://www.python.org/downloads/ (отметь "Add Python to PATH").
    pause
    exit /b 1
)

if not exist ".venv\Scripts\python.exe" (
    echo [OnePE Voice] Первая настройка окружения...
    %PY_CMD% -m venv .venv
    if errorlevel 1 (
        echo [OnePE Voice] Ошибка создания venv.
        pause
        exit /b 1
    )
)

set "VENV_PY=.venv\Scripts\python.exe"
set "VENV_PYW=.venv\Scripts\pythonw.exe"
set "REQ_STAMP=.venv\.deps_v3_ok"

if not exist "%REQ_STAMP%" (
    echo [OnePE Voice] Устанавливаю зависимости (GUI, звук, бинды)...
    "%VENV_PY%" -m pip install --disable-pip-version-check --quiet -r requirements.txt
    if errorlevel 1 (
        echo [OnePE Voice] Ошибка установки зависимостей. Проверь интернет и попробуй снова.
        pause
        exit /b 1
    )
    echo ok>"%REQ_STAMP%"
)

if exist "%VENV_PYW%" (
    start "" "%VENV_PYW%" onepe_gui.py %*
    exit /b 0
)
start "" "%VENV_PY%" onepe_gui.py %*
exit /b 0
