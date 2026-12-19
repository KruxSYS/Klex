; Klex for Windows — per-user installer (no admin rights): %LOCALAPPDATA%\Programs\Klex,
; a Start-menu shortcut, an uninstaller registered under HKCU (Apps & features).
; /S installs silently; the in-app updater runs "setup.exe /S /UPDATE", which also relaunches Klex.
; Built by package.sh:  makensis -DVERSION=1.1.0 -DSRC=<staging dir> -DOUT=<setup.exe> klex.nsi
Unicode true
!include "MUI2.nsh"
!include "FileFunc.nsh"

!ifndef VERSION
  !define VERSION "0.0.0"
!endif
!define APP "Klex"
!define PUBLISHER "KruxSYS"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\Klex"

Name "${APP}"
OutFile "${OUT}"
InstallDir "$LOCALAPPDATA\Programs\Klex"
InstallDirRegKey HKCU "Software\Klex" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma
BrandingText "Klex ${VERSION} by KruxSYS"
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "Klex"
VIAddVersionKey "CompanyName" "KruxSYS"
VIAddVersionKey "FileDescription" "Klex for Windows installer"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "KruxSYS"

!define MUI_ICON "${SRC}\klex.ico"
!define MUI_UNICON "${SRC}\klex.ico"
!define MUI_FINISHPAGE_RUN "$INSTDIR\klex.exe"
!define MUI_FINISHPAGE_RUN_TEXT "Start Klex"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Section "Klex" SecMain
  SetOutPath "$INSTDIR"
  ; An update replaces a running copy: the updater exits first, but give it a moment.
  Sleep 500
  File "${SRC}\klex.exe"
  File "${SRC}\libmpv-2.dll"
  File "${SRC}\klex.ico"
  SetOutPath "$INSTDIR\licenses"
  File /r "${SRC}\licenses\*.*"
  SetOutPath "$INSTDIR"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  CreateShortCut "$SMPROGRAMS\Klex.lnk" "$INSTDIR\klex.exe" "" "$INSTDIR\klex.ico" 0
  WriteRegStr HKCU "Software\Klex" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayName" "Klex"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINST_KEY}" "Publisher" "${PUBLISHER}"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayIcon" "$INSTDIR\klex.ico"
  WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "URLInfoAbout" "https://klex.kruxsys.com"
  WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" '"$INSTDIR\uninstall.exe"'
  WriteRegStr HKCU "${UNINST_KEY}" "QuietUninstallString" '"$INSTDIR\uninstall.exe" /S'
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1
  ${GetSize} "$INSTDIR" "/S=0K" $0 $1 $2
  WriteRegDWORD HKCU "${UNINST_KEY}" "EstimatedSize" "$0"
  ; The in-app updater: start the new version once it is in place.
  ${GetParameters} $R0
  ${GetOptions} $R0 "/UPDATE" $R1
  IfErrors +2 0
    Exec '"$INSTDIR\klex.exe"'
SectionEnd

Section "Uninstall"
  Delete "$INSTDIR\klex.exe"
  Delete "$INSTDIR\libmpv-2.dll"
  Delete "$INSTDIR\klex.ico"
  RMDir /r "$INSTDIR\licenses"
  Delete "$INSTDIR\uninstall.exe"
  RMDir "$INSTDIR"
  Delete "$SMPROGRAMS\Klex.lnk"
  DeleteRegKey HKCU "${UNINST_KEY}"
  DeleteRegKey HKCU "Software\Klex"
  ; Settings, downloads and the sign-in (Credential Manager) stay, as with most apps.
SectionEnd
