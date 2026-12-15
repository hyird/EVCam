@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0" || exit /b 1
where py >nul 2>&1
if errorlevel 1 (
    python deploy\release.py %*
) else (
    py -3 deploy\release.py %*
)
set "RESULT=%ERRORLEVEL%"
popd
pause
exit /b %RESULT%
