@echo off
chcp 65001 >nul
title Signa
cd /d "%~dp0"
echo.
echo  Signa — служба склада (тестовый запуск, без установщика)
echo.
net session >nul 2>&1
if %errorlevel%==0 (
  netsh advfirewall firewall delete rule name="Signa" >nul 2>&1
  netsh advfirewall firewall add rule name="Signa" dir=in action=allow protocol=TCP localport=7080,7443 >nul
  echo  Брандмауэр: порты 7080 и 7443 открыты.
) else (
  echo  ВНИМАНИЕ: запустите start.cmd от имени администратора,
  echo  иначе брандмауэр Windows не пустит ТСД к службе.
)
echo.
echo  Откройте панель в браузере по сетевому адресу этого компьютера:
powershell -NoProfile -Command "Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } | ForEach-Object { '     http://' + $_.IPAddress + ':7080/' }"
echo  (не localhost — иначе в QR для ТСД попадёт localhost)
echo.
echo  Остановить службу — закрыть это окно или нажать Ctrl+C.
echo.
Signa.Service.exe --Signa:DataRoot="%~dp0data"
pause
