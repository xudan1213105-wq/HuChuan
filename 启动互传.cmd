@echo off
cd /d "%~dp0"
if exist "out\hu-chuan-candidate-1.7.0\HuChuan-1.7.0.exe" (
  start "" "out\hu-chuan-candidate-1.7.0\HuChuan-1.7.0.exe"
) else (
  start "" "out\v1.7\HuChuan.exe"
)
