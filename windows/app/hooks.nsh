; The phone connects to the PC, so Windows Firewall must let it in. Only this app, only from the same network.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Twining"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Twining" dir=in action=allow program="$INSTDIR\twining.exe" protocol=TCP remoteip=localsubnet profile=any'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Twining" dir=in action=allow program="$INSTDIR\twining.exe" protocol=UDP localport=5353 remoteip=localsubnet profile=any'
  CreateShortcut "$SENDTO\Twining.lnk" "$INSTDIR\twining.exe"
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Twining"'
  Delete "$SENDTO\Twining.lnk"
!macroend
