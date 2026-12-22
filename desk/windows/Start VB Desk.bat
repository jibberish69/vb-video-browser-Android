@echo off
rem VB Desk: needs Java 17 or newer (64-bit) and VLC 3.x (64-bit) installed.
rem No crash or memory dumps are written, and no tool can attach to read memory (they could hold keys or names).
cd /d "%~dp0"
start "" javaw -XX:-CreateCoredumpOnCrash -XX:ErrorFile=NUL -XX:-HeapDumpOnOutOfMemoryError -XX:+DisableAttachMechanism -Djdk.httpclient.keepalive.timeout=20 -jar "VB-Desk-1.3.0-windows-x64.jar"
