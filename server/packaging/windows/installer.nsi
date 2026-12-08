; Graphos installer (NSIS). Built by CI:
;   makensis -DVERSION=1.2.3 -DEXE=path\to\Graphos.exe -DOUTFILE=Graphos-Setup.exe installer.nsi
Unicode true
!include "MUI2.nsh"

!ifndef VERSION
  !define VERSION "1.2.1"
!endif
!ifndef VERSION_NUMBER  ; plain numbers for the file version (VERSION may be e.g. 1.3.0-beta.1)
  !define VERSION_NUMBER "${VERSION}"
!endif
!ifndef EXE
  !define EXE "Graphos.exe"
!endif
!ifndef OUTFILE
  !define OUTFILE "Graphos-Setup.exe"
!endif

Name "Graphos"
OutFile "${OUTFILE}"
InstallDir "$PROGRAMFILES64\Graphos"
InstallDirRegKey HKLM "Software\Graphos" "InstallDir"
RequestExecutionLevel admin
SetCompressor /SOLID lzma

!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\Graphos"
!define MUI_ICON "graphos.ico"
!define MUI_UNICON "graphos.ico"
!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN
!define MUI_FINISHPAGE_RUN_TEXT "Start Graphos"
!define MUI_FINISHPAGE_RUN_FUNCTION LaunchAsUser

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

VIProductVersion "${VERSION_NUMBER}.0"
VIAddVersionKey "ProductName" "Graphos"
VIAddVersionKey "FileDescription" "Graphos installer"
VIAddVersionKey "FileVersion" "${VERSION_NUMBER}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "MIT License"

Function .onInit
  SetRegView 64
FunctionEnd

Function un.onInit
  SetRegView 64
FunctionEnd

; The installer runs elevated; start the app through Explorer so it runs as the normal user.
Function LaunchAsUser
  Exec '"$WINDIR\explorer.exe" "$INSTDIR\Graphos.exe"'
FunctionEnd

Section "Graphos"
  ; close a running copy so it can be replaced
  nsExec::Exec 'taskkill /F /IM Graphos.exe'
  SetShellVarContext all
  SetOutPath "$INSTDIR"
  File "/oname=Graphos.exe" "${EXE}"
  WriteUninstaller "$INSTDIR\Uninstall.exe"

  CreateShortcut "$SMPROGRAMS\Graphos.lnk" "$INSTDIR\Graphos.exe"
  CreateShortcut "$DESKTOP\Graphos.lnk" "$INSTDIR\Graphos.exe"

  ; Let the phone reach Graphos without a firewall prompt. First remove every existing rule for
  ; this exe: Windows' own "allow access?" prompt leaves BLOCK rules that override allow rules.
  nsExec::Exec 'netsh advfirewall firewall delete rule name=all program="$INSTDIR\Graphos.exe"'
  nsExec::Exec 'netsh advfirewall firewall add rule name="Graphos" dir=in action=allow program="$INSTDIR\Graphos.exe" enable=yes profile=any'
  WriteRegStr HKLM "Software\Graphos" "FirewallProgram" "$INSTDIR\Graphos.exe"

  WriteRegStr HKLM "Software\Graphos" "InstallDir" "$INSTDIR"
  WriteRegStr HKLM "${UNINST_KEY}" "DisplayName" "Graphos"
  WriteRegStr HKLM "${UNINST_KEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "${UNINST_KEY}" "Publisher" "Graphos"
  WriteRegStr HKLM "${UNINST_KEY}" "DisplayIcon" "$INSTDIR\Graphos.exe"
  WriteRegStr HKLM "${UNINST_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKLM "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKLM "${UNINST_KEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  nsExec::Exec 'taskkill /F /IM Graphos.exe'
  SetShellVarContext all
  nsExec::Exec 'netsh advfirewall firewall delete rule name=all program="$INSTDIR\Graphos.exe"'
  Delete "$SMPROGRAMS\Graphos.lnk"
  Delete "$DESKTOP\Graphos.lnk"
  Delete "$INSTDIR\Graphos.exe"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKLM "${UNINST_KEY}"
  DeleteRegKey HKLM "Software\Graphos"
SectionEnd
