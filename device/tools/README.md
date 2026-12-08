# Bench tools (Windows)

Two small helpers for testing the box from the PC it is plugged into. Nothing to install.

## `serial.ps1`: the box's serial port

```
powershell -File device/tools/serial.ps1 -Reset -Steps "6", "status", "2"
powershell -File device/tools/serial.ps1 -StepsFile steps.txt
```

Each step is either a number (seconds to listen and print) or a line to send. `-Reset` restarts
the box first. A steps file has one step per line, which is the way to send JSON (`say {"c":"hi"}`)
without fighting the shell's quoting. Only one program can hold COM5 at a time.

## `monitor.ps1`: a live view of the serial port

```
powershell -File device/tools/monitor.ps1
```

Prints what the box says as it says it, starting with a `status`. Type a command and press Enter
to send it (what is typed shows once Enter is pressed). Ctrl-C ends it and frees COM5.

## `BoxBle.cs`: the phone link over Bluetooth, without a phone

A console program that connects to the box's Bluetooth service, sends lines and prints what
comes back, signing in with the box's secret (`secret` on the serial port prints it).

Build once with the C# compiler that comes with Windows (run in PowerShell):

```powershell
$fw = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"; $meta = "$env:WINDIR\System32\WinMetadata"
& "$fw\csc.exe" /nologo /out:BoxBle.exe "/r:$meta\Windows.Devices.winmd" "/r:$meta\Windows.Foundation.winmd" "/r:$meta\Windows.Storage.winmd" "/r:$fw\System.Runtime.InteropServices.WindowsRuntime.dll" "/r:$fw\System.Runtime.dll" device\tools\BoxBle.cs
```

Run: `BoxBle.exe steps.txt <secret hex>`. Steps file, one per line: a number = seconds to listen,
`AUTH` = sign in (after a `{"c":"hi"}`), anything else is sent as it stands. Example:

```
{"c":"hi"}
1.5
AUTH
2
{"c":"next","id":1}
3
```

The messages are listed at the top of `device/firmware/boopbox/link.h`.

The cards on the box, the same way (after `AUTH`): which there are, one card with its songs, a
card that is only tapped and starts over when tapped again, and a card forgotten:

```
{"c":"cards","id":1}
3
{"c":"cardget","uid":"04A1B2C3","id":2}
2
{"c":"cardset","uid":"04A1B2C3","lift":"keep","again":"restart","id":3}
2
{"c":"cardrm","uid":"04A1B2C3","id":4}
2
```

Without Bluetooth, each of them can be typed on the serial port after `say `.
