@echo off
setlocal
set "exe=%~dp0out\v1.7.5\HuChuan.exe"
if not exist "%exe%" (
  echo Run build.ps1 first.
  exit /b 1
)
start "" "%exe%"
