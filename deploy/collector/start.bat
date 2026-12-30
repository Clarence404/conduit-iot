@echo off
rem Runs the collector from its own folder. Uses runtime\bin\java.exe when present, otherwise the Java on PATH (21 or later).
cd /d "%~dp0"
set "JAVA=java"
if exist "runtime\bin\java.exe" set "JAVA=runtime\bin\java.exe"
"%JAVA%" -Xmx256m -XX:+ExitOnOutOfMemoryError -jar conduit-collector.jar
echo The collector has stopped. See the messages above and logs\conduit-collector.log
pause
