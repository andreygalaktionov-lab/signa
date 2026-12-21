; Signa setup texts: English. Same keys in ru.isl, uz.isl, en.isl (ADR-0003).
[Messages]
WelcomeLabel2=This will install [name/ver], the warehouse service for TSD terminals.%n%nSigna runs as a Windows service and starts with the computer. Program: Program Files\Signa; data (database, logs, certificate): C:\ProgramData\Signa. Ports 7080 (web panel) and 7443 (TSD) will be opened in Windows Firewall.%n%nThe computer must be on the same network as the terminals.
FinishedLabelNoIcons=Signa is installed and running.%n%nPanel: Start menu → Signa (or http://localhost:7080/ in a browser). The first database start takes up to a minute. Pair terminals on the Devices page.
FinishedLabel=Signa is installed and running.%n%nPanel: Start menu → Signa (or http://localhost:7080/ in a browser). The first database start takes up to a minute. Pair terminals on the Devices page.

[CustomMessages]
ShortcutComment=Signa web panel
OpenPanel=Open the Signa panel
PortPanel=web panel
PortApi=TSD API
PortDb=database
ProcessPid=process with PID %1
PortBusyLine=• port %1 (%2) is in use: %3
PortExcludedLine=• port %1 (%2) is reserved by Windows (range %3 — Hyper-V, WSL or Docker)
PortsBusyHead=Signa cannot work: the ports it needs are in use.
PortsBusyTail=What to do: close or reconfigure that program (if it is an old Signa copy started from start.cmd, close its window), then click Back and Install again. For a reserved port: restart the computer or contact Viant support.
ServiceStopFailed=The running Signa service did not stop within 2 minutes.%n%nWhat to do: open Services (services.msc), stop the Signa service and run Setup again. Data is kept.
ServiceDescription=Signa warehouse service: TSD API, web panel, embedded PostgreSQL.
StatusService=Registering the Signa service...
StatusFirewall=Opening ports 7080 and 7443 in Windows Firewall...
StatusStarting=Starting the Signa service...
ServiceCreateFailed=Could not register the Signa Windows service.%n%nWhat to do: run Setup as administrator again. If that does not help, send the setup log ("Setup Log" file in the TEMP folder) to support.
ServiceStartFailed=Signa is installed but the service did not start.%n%nWhat to do: open http://localhost:7080/ in a minute — the panel shows the reason. If the panel does not open, send the logs from %1 to support.
DeleteDataAsk=Delete Signa data too?%n%nFolder %1 holds the database (tasks, scans, devices, users), logs, backups and the certificate (without it every TSD must be paired again).%n%nYes — delete permanently.%nNo — keep data (recommended): a new Signa install picks it up.
